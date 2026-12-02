package sugarlyzer.tester.tools

import sugarlyzer.models.ProgramSpecification

import cats.effect.{IO}
import os._
import io.circe._
import io.circe.jawn.decodeFile
import sugarlyzer.tester.parsing.CompileCommands

case class InferAlarm(
    bug_type: String,
    qualifier: String,
    column: Int,
    line: Int,
    file: String
) derives Decoder

object InferTool extends AnalysisTool {
  def name(): String = { "Infer" }

  def run(spec: ProgramSpecification): IO[ToolRun] = {
    for {
      result <- analyzeFiles(spec)
    } yield result
  }

  def analyzeFiles(spec: ProgramSpecification): IO[ToolRun] = {
    val rootDir             = os.Path(spec.rootDir)
    val compileCommandsPath = rootDir / "compile_commands.json"
    val reportJsonPath = os.Path(spec.rootDir) / "infer-out" / "report.json"

    for {
      _ <- IO.blocking {
        os.proc(
          "sed",
          "-i",
          "s/-fno-guess-branch-probability//g",
          compileCommandsPath.toString
        ).call(cwd = rootDir): Unit

        val procCapture = os.proc(
          "infer",
          "capture",
          "--keep-going",
          "--compilation-database",
          compileCommandsPath.toString
        ).call(
          cwd = rootDir,
          check = false,
          stdout = os.Inherit,
          stderr = os.Inherit
        )
        if (procCapture.exitCode != 0)
          throw new RuntimeException(
            s"infer capture failed (exit ${procCapture.exitCode})"
          )

        val proc = os.proc(
          "infer",
          "analyze",
          "--jobs",
          "1"
        ).call(
          cwd = rootDir,
          check = false,
          stdout = os.Inherit,
          stderr = os.Inherit
        )
        if (proc.exitCode != 0)
          throw new RuntimeException(
            s"infer analyze failed (exit ${proc.exitCode})"
          )
      }
      alarms   <- parseOutput(spec, reportJsonPath)
      commands <- CompileCommands.parse(compileCommandsPath)
      captured <- capturedSourceFiles(rootDir)
    } yield {
      // Infer analyzes the whole program at once, so there is no per-file
      // time; a file counts as analyzed if infer captured it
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

  /** Source files present in infer-out, or None if infer can't list them */
  def capturedSourceFiles(rootDir: Path): IO[Option[Set[Path]]] =
    IO.blocking {
      val proc = os.proc("infer", "debug", "--source-files").call(
        cwd = rootDir,
        check = false,
        stderr = os.Pipe
      )
      if (proc.exitCode != 0) {
        println(
          s"Could not list infer's captured files (exit ${proc.exitCode})"
        )
        None
      } else {
        Some(
          proc.out.lines()
            .map(_.trim)
            .filter(_.nonEmpty)
            .flatMap(l => scala.util.Try(os.Path(l, rootDir)).toOption)
            .toSet
        )
      }
    }

  def parseOutput(
      spec: ProgramSpecification,
      resultPath: Path
  ): IO[List[ToolAlarm]] = {
    IO.blocking {
      decodeFile[List[InferAlarm]](resultPath.toIO) match {
        case Right(alarms) => normalizeAlarms(spec, alarms)
        case Left(error)   => throw new RuntimeException(s"Parse error: $error")
      }
    }
  }

  def normalizeAlarms(
      spec: ProgramSpecification,
      inferAlarms: List[InferAlarm]
  ): List[ToolAlarm] = {
    inferAlarms.map { ia =>
      ToolAlarm(
        alarmType = ia.bug_type,
        description = ia.qualifier,
        line = ia.line,
        fileLocation = spec.rootDir + "/" + ia.file
      )
    }
  }
}
