package sugarlyzer.tester.tools

import sugarlyzer.models.ProgramSpecification

import cats.effect.{IO}
import os._
import sugarlyzer.tester.parsing._
import cats.syntax.all._
import com.dd.plist.PropertyListParser
import com.dd.plist.NSDictionary
import com.dd.plist.NSArray

object ClangTool extends AnalysisTool {
  def name(): String = { "Clang" }

  def run(spec: ProgramSpecification): IO[ToolRun] = {
    for {
      results <- analyzeFiles(spec)
      alarms = results.flatMap(_._2)
    } yield ToolRun(alarms, results.map(_._1))
  }

  def analyzeFiles(
      spec: ProgramSpecification
  ): IO[List[(FileAnalysis, List[ToolAlarm])]] = {
    val rootDir             = os.Path(spec.rootDir)
    val compileCommandsPath = rootDir / "compile_commands.json"

    for {
      _ <- IO.blocking {
        os.proc(
          "sed",
          "-i",
          "s/-fno-guess-branch-probability//g",
          compileCommandsPath.toString
        ).call(cwd = rootDir): Unit
      }
      commands <- CompileCommands.parse(compileCommandsPath)

      alarms <- commands.zipWithIndex.traverse {
        case (cmd, i) =>
          IO.blocking {
            val uniqueResultsDir =
              rootDir / "clang_results" / s"out-$i"
            os.remove.all(uniqueResultsDir)
            os.makeDir.all(uniqueResultsDir)

            val reportXMLLocation = uniqueResultsDir / "report.plist"

            def filterFlags(args: List[String]): List[String] = {
              args match {
                case head :: tail if head.startsWith("gcc") || head == "cc" =>
                  filterFlags(tail)
                case "-o" :: _ :: tail =>
                  filterFlags(tail)
                case "" :: tail =>
                  filterFlags(tail)
                case "-fno-guess-branch-probability" :: tail =>
                  filterFlags(tail)
                // Projects built with -Werror (e.g. busybox allyesconfig) would
                // turn clang's warnings about gcc-only flags into fatal errors
                case flag :: tail
                    if flag == "-Werror" || flag.startsWith("-Werror=") =>
                  filterFlags(tail)
                case head :: tail =>
                  head :: filterFlags(tail)
                case Nil =>
                  Nil
              }
            }

            val cleanCmdArgs = filterFlags(cmd.arguments)

            val start = System.nanoTime()

            val proc = os.proc(
              "clang-11",
              "--analyze",
              "-Xanalyzer",
              "-analyzer-output=plist",
              "-o",
              reportXMLLocation.toString,
              cleanCmdArgs
            ).call(
              cwd = os.Path(cmd.directory),
              stdout = os.Inherit,
              mergeErrIntoOut = true,
              check = false
            )

            val end          = System.nanoTime()
            val analysisTime = (end - start) / 1e9d

            if (proc.exitCode != 0)
              println(
                s"Clang failed on ${cmd.file} (exit ${proc.exitCode}), command: ${cmd}"
              )

            (reportXMLLocation, analysisTime, proc.exitCode)
          }
            .flatMap { case (path, time, exitCode) =>
              parseOutput(spec, path).map { alarms =>
                val file = FileAnalysis(
                  file = os.Path(cmd.file, os.Path(cmd.directory)).toString,
                  status =
                    if (exitCode == 0) FileStatus.Ok else FileStatus.Failed,
                  timeSeconds = Some(time),
                  exitCode = Some(exitCode),
                  alarms = alarms.length
                )
                (file, alarms)
              }
            }
      }
    } yield alarms
  }

  def parseOutput(
      spec: ProgramSpecification,
      resultPath: os.Path
  ): IO[List[ToolAlarm]] = IO.blocking {
    if (!os.exists(resultPath)) {
      List.empty[ToolAlarm]
    } else {
      val file = resultPath.toIO

      val rootDict = PropertyListParser.parse(file).asInstanceOf[NSDictionary]

      val filesArray = rootDict.objectForKey("files").asInstanceOf[NSArray]
      val fileNames  = filesArray.getArray.map(_.toString)

      val rootDirPath = java.nio.file.Paths.get(spec.rootDir.toString)
      val fileStream  = java.nio.file.Files.walk(rootDirPath)

      val fileMap =
        try {
          fileStream.toArray
            .map(_.asInstanceOf[java.nio.file.Path])
            .filter(java.nio.file.Files.isRegularFile(_))
            .map(p => p.getFileName.toString -> p.toAbsolutePath.toString)
            .toMap
        } finally {
          fileStream.close()
        }

      val diagnostics =
        rootDict.objectForKey("diagnostics").asInstanceOf[NSArray]

      (0 until diagnostics.count()).map { i =>
        val bugDict = diagnostics.objectAtIndex(i).asInstanceOf[NSDictionary]

        val bugType = bugDict.objectForKey("check_name").toString

        val description = bugDict.objectForKey("description").toString

        val locDict =
          bugDict.objectForKey("location").asInstanceOf[NSDictionary]
        val line    = locDict.objectForKey("line").toString.toInt
        val fileIdx = locDict.objectForKey("file").toString.toInt

        val fileName =
          if (fileIdx < fileNames.length) fileNames(fileIdx) else "Unknown"

        val absolutePath = fileMap.getOrElse(fileName, fileName)

        ToolAlarm(
          alarmType = bugType,
          description = description,
          line = line,
          fileLocation = absolutePath
        )
      }.toList
    }
  }
}
