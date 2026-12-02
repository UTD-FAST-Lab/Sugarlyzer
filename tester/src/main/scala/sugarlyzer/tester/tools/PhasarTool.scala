package sugarlyzer.tester.tools

import cats.effect.IO
import sugarlyzer.models.ProgramSpecification
import cats.implicits._

object PhasarTool extends AnalysisTool {
  def name(): String = { "Phasar" }

  def run(spec: ProgramSpecification): IO[ToolRun] = {
    for {
      _       <- IO.println(s"Running WLLVM strategy for ${spec}")
      bcFiles <- extractBitcode(spec.rootDir, spec.targetBinaries)
      results <-
        bcFiles.traverse {
          case (bcFile) => runPhasarOnFile(spec, bcFile)
        }
      flatAlarms = results.flatMap(_._2)
      _ <- IO.println(s"[TOOL] Got ${flatAlarms.length} alarms")
    } yield ToolRun(flatAlarms, results.map(_._1))
  }

  def extractBitcode(
      targetDir: String,
      targetBinaries: List[String]
  ): IO[List[String]] = {
    val targetPath = os.Path(targetDir)

    targetBinaries.traverse { targetBinary =>
      IO.blocking {
        val binaryPath = targetPath / os.RelPath(targetBinary)
        if (os.exists(binaryPath)) {
          val proc = os.proc("extract-bc", binaryPath.toString)
            .call(
              cwd = os.Path(targetDir),
              check = false
            )

          if (proc.exitCode != 0)
            throw new RuntimeException(
              s"extract-bc failed for $binaryPath (exit ${proc.exitCode})"
            )

          val bcPath = s"${binaryPath}.bc"
          if (!os.exists(os.Path(bcPath)))
            println(s"extract-bc ran but output file missing: $bcPath")

          Some(bcPath)
        } else {
          println(s"${binaryPath} does not exist")
          None
        }
      }
    }.map(_.flatten)
  }

  def runPhasarOnFile(
      spec: ProgramSpecification,
      bcFile: String
  ): IO[(FileAnalysis, List[ToolAlarm])] =
    IO.blocking {
      val start      = System.nanoTime()
      val targetDir  = spec.rootDir
      val bcName     = os.Path(bcFile).baseName
      val resultsDir = os.Path(targetDir) / s"${bcName}_results"
      if (os.exists(resultsDir)) os.remove.all(resultsDir)
      os.makeDir.all(resultsDir)

      val proc = os.proc(
        "/phasar/build/tools/phasar-llvm/phasar-llvm",
        "-D",
        "IFDSUninitializedVariables",
        "-m",
        bcFile,
        "-O",
        resultsDir.toString,
        "--emit-text-report"
      ).call(
        cwd = os.Path(targetDir),
        stdout = os.Inherit,
        mergeErrIntoOut = true,
        check = false
      )

      val alarms = if (proc.exitCode != 0) {
        println(s"Phasar Failed. Exit code: ${proc.exitCode}")
        List.empty[ToolAlarm]
      } else {
        os.walk(resultsDir).find(_.last == "psr-report.txt") match {
          case Some(reportFile) => parseOutput(spec, os.read(reportFile))
          case None             => List.empty[ToolAlarm]
        }
      }
      val file = FileAnalysis(
        file = bcFile,
        status =
          if (proc.exitCode == 0) FileStatus.Ok else FileStatus.Failed,
        timeSeconds = Some((System.nanoTime() - start) / 1e9d),
        exitCode = Some(proc.exitCode),
        alarms = alarms.length
      )
      (file, alarms)

    }

  def parseOutput(
      spec: ProgramSpecification,
      content: String
  ): List[ToolAlarm] = {
    val lineRegex = """Line\s+:\s+(\d+)""".r
    val fileRegex = """File\s+:\s+(.+)""".r
    val funcRegex = """Function\s+:\s+(.+)""".r

    content.split("---------------------------------").drop(1).flatMap {
      chunk =>
        for {
          line <- lineRegex.findFirstMatchIn(chunk).map(_.group(1).toInt)
          file <- fileRegex.findFirstMatchIn(chunk).map(_.group(1))
          if file != "Unknown"
          func <- funcRegex.findFirstMatchIn(chunk).map(_.group(1))
          if func != "Unknown"
        } yield ToolAlarm(
          alarmType = "UninitializedVariable",
          description = s"Uninitialized variable potential in $func",
          line = line,
          fileLocation = spec.rootDir + "/" + file
        )
    }.toList
  }

}
