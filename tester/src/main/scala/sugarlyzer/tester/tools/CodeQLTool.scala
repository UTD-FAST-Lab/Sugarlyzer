package sugarlyzer.tester.tools

import sugarlyzer.models.ProgramSpecification

import cats.effect.IO
import io.circe._
import io.circe.jawn.decodeFile
import os._
import sugarlyzer.tester.parsing.{CompileCommand, CompileCommands}

case class SarifArtifactLocation(uri: String) derives Decoder
case class SarifRegion(startLine: Option[Int]) derives Decoder
case class SarifPhysicalLocation(
    artifactLocation: SarifArtifactLocation,
    region: Option[SarifRegion]
) derives Decoder
case class SarifLocation(physicalLocation: Option[SarifPhysicalLocation])
    derives Decoder
case class SarifMessage(text: String) derives Decoder
case class SarifResult(
    ruleId: String,
    message: SarifMessage,
    locations: Option[List[SarifLocation]]
) derives Decoder
case class SarifRun(results: List[SarifResult]) derives Decoder
case class SarifLog(runs: List[SarifRun]) derives Decoder

/** CodeQL builds one database for the whole program by tracing every compile
  * command, then runs a query suite over it, like Infer's capture/analyze.
  */
object CodeQLTool extends AnalysisTool {
  def name(): String = { "CodeQL" }

  val querySuite =
    "codeql/cpp-queries:codeql-suites/cpp-security-and-quality.qls"

  def run(spec: ProgramSpecification): IO[ToolRun] = {
    val rootDir             = os.Path(spec.rootDir)
    val compileCommandsPath = rootDir / "compile_commands.json"
    val outDir              = rootDir / "codeql_results"
    val dbDir               = outDir / "db"
    val buildScript         = outDir / "build.sh"
    val sarifPath           = outDir / "report.sarif"

    for {
      commands <- CompileCommands.parse(compileCommandsPath)
      _ <- IO.blocking {
        os.remove.all(outDir)
        os.makeDir.all(outDir)
        os.write(buildScript, buildScriptFor(commands))

        val procCreate = os.proc(
          "codeql",
          "database",
          "create",
          dbDir.toString,
          "--language=c-cpp",
          s"--source-root=${rootDir}",
          s"--command=bash ${buildScript}",
          "--threads=1",
          "--overwrite"
        ).call(
          cwd = rootDir,
          check = false,
          stdout = os.Inherit,
          stderr = os.Inherit
        )
        if (procCreate.exitCode != 0)
          throw new RuntimeException(
            s"codeql database create failed (exit ${procCreate.exitCode})"
          )

        val procAnalyze = os.proc(
          "codeql",
          "database",
          "analyze",
          dbDir.toString,
          querySuite,
          "--format=sarif-latest",
          s"--output=${sarifPath}",
          "--threads=1"
        ).call(
          cwd = rootDir,
          check = false,
          stdout = os.Inherit,
          stderr = os.Inherit
        )
        if (procAnalyze.exitCode != 0)
          throw new RuntimeException(
            s"codeql database analyze failed (exit ${procAnalyze.exitCode})"
          )
      }
      alarms   <- parseOutput(spec, sarifPath)
      captured <- extractedSourceFiles(dbDir)
    } yield {
      // Like Infer, CodeQL analyzes the whole program at once, so there is no
      // per-file time; a file counts as analyzed if it is in the database
      val alarmsByFile = alarms.groupBy(_.fileLocation)
      val files = commands.map { cmd =>
        val path = os.Path(cmd.file, os.Path(cmd.directory))
        FileAnalysis(
          file = path.toString,
          status = captured match {
            case Some(set) if set.contains(path) => FileStatus.Ok
            case Some(_)                         => FileStatus.Failed
            case None                            => FileStatus.Unknown
          },
          timeSeconds = None,
          exitCode = None,
          alarms = alarmsByFile.get(path.toString).map(_.length).getOrElse(0)
        )
      }
      ToolRun(alarms, files)
    }
  }

  /** A script replaying every compile command under CodeQL's tracer. Objects go
    * to /dev/null so the workspace is untouched, and a failing command does not
    * stop the rest: the extractor still records what it could parse.
    */
  def buildScriptFor(commands: List[CompileCommand]): String = {
    def quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    def withoutOutput(args: List[String]): List[String] = args match {
      case "-o" :: _ :: tail => withoutOutput(tail)
      case head :: tail      => head :: withoutOutput(tail)
      case Nil               => Nil
    }

    val lines = commands.map { cmd =>
      val args = withoutOutput(cmd.arguments.filter(_.nonEmpty)) ++
        List("-o", "/dev/null")
      s"(cd ${quote(cmd.directory)} && ${args.map(quote).mkString(" ")})" +
        s" || echo 'compile failed: ${cmd.file.replace("'", "")}' >&2"
    }
    ("#!/bin/bash" :: lines ++ List("exit 0")).mkString("", "\n", "\n")
  }

  /** Absolute paths of the sources stored in the database's src.zip, or None
    * if the archive can't be listed
    */
  def extractedSourceFiles(dbDir: Path): IO[Option[Set[Path]]] =
    IO.blocking {
      val srcZip = dbDir / "src.zip"
      if (!os.exists(srcZip)) {
        println(s"No source archive in the CodeQL database at $dbDir")
        None
      } else {
        val zip = new java.util.zip.ZipFile(srcZip.toIO)
        try {
          import scala.jdk.CollectionConverters._
          Some(
            zip.entries().asScala
              .filterNot(_.isDirectory)
              .flatMap(e =>
                scala.util.Try(os.Path("/" + e.getName.stripPrefix("/")))
                  .toOption
              )
              .toSet
          )
        } finally zip.close()
      }
    }

  def parseOutput(
      spec: ProgramSpecification,
      resultPath: Path
  ): IO[List[ToolAlarm]] = IO.blocking {
    decodeFile[SarifLog](resultPath.toIO) match {
      case Right(log)  => normalizeAlarms(os.Path(spec.rootDir), log)
      case Left(error) => throw new RuntimeException(s"Parse error: $error")
    }
  }

  def normalizeAlarms(rootDir: Path, log: SarifLog): List[ToolAlarm] =
    for {
      run    <- log.runs
      result <- run.results
      // CodeQL puts the primary location first
      phys <- result.locations.getOrElse(Nil).flatMap(_.physicalLocation)
        .take(1)
    } yield ToolAlarm(
      alarmType = result.ruleId,
      description = result.message.text,
      line = phys.region.flatMap(_.startLine).getOrElse(0),
      fileLocation = resolveUri(rootDir, phys.artifactLocation.uri)
    )

  /** SARIF URIs are relative to the source root, or file: URIs outside it */
  def resolveUri(rootDir: Path, uri: String): String =
    if (uri.startsWith("file:")) java.nio.file.Paths.get(new java.net.URI(uri))
      .toString
    else (rootDir / os.RelPath(new java.net.URI(uri).getPath))
      .toString
}
