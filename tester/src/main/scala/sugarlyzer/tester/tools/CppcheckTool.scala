package sugarlyzer.tester.tools

import cats.effect.IO
import cats.syntax.all._
import sugarlyzer.models.ProgramSpecification
import sugarlyzer.tester.parsing.CompileCommands
import scala.xml.XML
import scala.util.control.NonFatal

object CppcheckTool extends AnalysisTool {
  def name(): String = { "Cppcheck" }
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
      commands <- CompileCommands.parse(compileCommandsPath)

      alarms <- commands.zipWithIndex.traverse {
        case (cmd, i) =>
          IO.blocking {
            val uniqueResultsDir =
              rootDir / "cppcheck_results" / s"out-$i"
            os.remove.all(uniqueResultsDir)
            os.makeDir.all(uniqueResultsDir)

            val reportXMLLocation = uniqueResultsDir / "report.xml"

            val start = System.nanoTime()

            val includeFlags = cmd.arguments.filter(_.startsWith("-I"))
            val absoluteSource = if (cmd.file.startsWith("/")) cmd.file
            else s"${cmd.directory}/${cmd.file}"

            val cppcheckArgs = Seq(
              "cppcheck",
              "--max-configs=1",
              "--enable=all",
              "--xml",
              "--quiet",
              s"--output-file=${reportXMLLocation.toString}"
            ) ++ includeFlags :+ absoluteSource

            val proc = os.proc(cppcheckArgs).call(
              cwd = os.Path(cmd.directory),
              stdout = os.Inherit,
              mergeErrIntoOut = true,
              check = false
            )

            val end          = System.nanoTime()
            val analysisTime = (end - start) / 1e9

            if (proc.exitCode != 0)
              println(
                s"Cppcheck failed on ${cmd.file} (exit ${proc.exitCode}), command: ${cmd}"
              )

            (reportXMLLocation, analysisTime, proc.exitCode, absoluteSource)
          }
            .flatMap { case (path, time, exitCode, source) =>
              parseOutput(spec, path).map { alarms =>
                val file = FileAnalysis(
                  file = source,
                  status =
                    if (exitCode == 0 && os.exists(path)) FileStatus.Ok
                    else FileStatus.Failed,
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
      try {
        val xmlRoot    = XML.loadFile(resultPath.toIO)
        val errorNodes = xmlRoot \ "errors" \ "error"
        val rootDir    = os.Path(spec.rootDir)

        errorNodes.toList.flatMap { node =>
          val bugType     = (node \ "@id").text
          val description = (node \ "@msg").text
          val locations   = node \ "location"

          locations.flatMap { loc =>
            val relativeFile = (loc \ "@file").text
            val line         = (loc \ "@line").text.toIntOption.getOrElse(0)

            val absolutePath =
              if (relativeFile.startsWith("/")) {
                relativeFile
              } else {
                try {
                  (rootDir / os.RelPath(relativeFile)).toString()
                } catch {
                  case NonFatal(_) => relativeFile
                }
              }

            if (os.exists(os.Path(absolutePath))) {
              Some(
                ToolAlarm(
                  alarmType = bugType,
                  description = description,
                  line = line,
                  fileLocation = absolutePath
                )
              )
            } else {
              None
            }
          }.toList
        }
      } catch {
        case NonFatal(e) =>
          println(s"Failed to parse XML at $resultPath: ${e.getMessage}")
          List.empty[ToolAlarm]
      }
    }
  }
}
