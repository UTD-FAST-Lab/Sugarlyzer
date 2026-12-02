package sugarlyzer.tester.strategies

import os._
import cats.effect.IO
import cats.effect.syntax.all._
import sugarlyzer.tester.tools.AnalysisTool
import sugarlyzer.tester.tools.TransformationAlarm
import sugarlyzer.common.Config.AppConfig
import sugarlyzer.models.*
import io.circe.generic.auto.*
import io.circe.syntax.*
import sugarlyzer.models.Configurator
import sugarlyzer.tester.parsing.CompileCommand
import sugarlyzer.tester.parsing.CompileCommands
import sugarlyzer.tester.sugarc.SugarCRunner.desugarFile
import sugarlyzer.tester.tools.FileStatus
import sugarlyzer.tester.metrics.{BuildMetrics, DesugarRecord}
import sugarlyzer.tester.sugarc.SugarCRunner
import scala.collection.parallel.CollectionConverters.*

object TransformationStrategy extends AnalysisStrategy {
  type Alarm = TransformationAlarm

  def sanitizeDescription(description: String): String = {
    val pattern_var    = """__(.*)_(?:\d*)""".r
    var sanitized_desc = pattern_var.replaceAllIn(description, m => m.group(1))
    val pattern_line   = """line \d+""".r
    sanitized_desc = pattern_line.replaceAllIn(sanitized_desc, "line X")
    val pattern_column = """column \d+""".r
    sanitized_desc = pattern_column.replaceAllIn(sanitized_desc, "column Y")
    sanitized_desc
  }
  def analyze(
      appConfig: AppConfig,
      spec: ProgramSpecification,
      tool: AnalysisTool
  ): IO[AnalysisResult[TransformationAlarm]] = {
    println(s"Running analysis for ${spec.name}")
    val workingDir = os.Path(appConfig.sharedPath) / os.RelPath(spec.rootDir)
    for {
      toolRun <- tool.run(spec.copy(rootDir = workingDir.toString))
      alarms <- IO.blocking {
        toolRun.alarms.map { finding =>
          val absoluteFilePath = os.Path(finding.fileLocation, workingDir)

          val model = SugarCRunner.findPresenceCondition(
            finding,
            absoluteFilePath
          )

          val ogFilePath = finding.fileLocation.replace(
            ".desugared",
            ""
          )

          TransformationAlarm(
            originalAlarm = finding,
            originalFile = ogFilePath,
            sanitizedDescription = sanitizeDescription(finding.description),
            lineInputFile = SugarCRunner.mapLineNumber(
              finding,
              absoluteFilePath
            ),
            presenceCondition = model,
            model = model.getModel,
            feasible = model.isSatisfiable
          )
        }
      }
    } yield AnalysisResult(
      alarms = alarms.filter(_.feasible),
      runs = List(toolRun)
    )
  }

  def build(
      appConfig: AppConfig,
      spec: ProgramSpecification
  ): IO[BuildMetrics] = {
    val workingDir = os.Path(appConfig.sharedPath) / os.RelPath(spec.rootDir)
    (for {
      _           <- IO.println("Preparing to build...")
      _           <- Configurator.stageAndBuild(appConfig, spec)
      compileCmds <- getCompileCommands(appConfig, spec)
      contexts = compileCmds.map(CompileCommands.extractContext)
      timedResults <- contexts.parTraverseN(appConfig.jobs) { ctx =>
        val logFilePath = ctx.file / os.up / s"${ctx.file.last}.log"
        val operation = desugarFile(
          fileToDesugar = ctx.file,
          logFile = logFilePath,
          includedFiles = ctx.incFiles ++ List(
            os.root / "SugarlyzerConfig" / "baseInc.h",
            os.root / "SugarlyzerConfig" / s"${spec.name}Inc.h",
            os.root / "SugarlyzerConfig" / s"${spec.name}Config.h"
          ),
          includedDirectories = ctx.incDirs ++ List(
            os.root / "SugarlyzerConfig",
            os.root / "SugarlyzerConfig" / "stdinc" / "usr" / "include",
            os.root / "SugarlyzerConfig" / "stdinc" / "usr" / "include" / "x86_64-linux-gnu",
            os.root / "SugarlyzerConfig" / "stdinc" / "usr" / "lib" / "gcc" / "x86_64-linux-gnu" / "9" / "include"
          ),
          commandLineDeclarations = ctx.cmdLineDefs,
          restrict = spec.name.toLowerCase() == "busybox"
        )

        operation.timed.map { case (duration, result) =>
          DesugarRecord(
            file = ctx.file.toString,
            status = result.fold(identity, _ => FileStatus.Ok),
            timeMs = duration.toMillis.toDouble
          )
        }
      }.timed
      (desugarWall, records) = timedResults
      // Only files that desugared successfully get analyzed
      succeeded = compileCmds.zip(records).collect {
        case (cmd, r) if r.status == FileStatus.Ok => cmd
      }
      _ <- IO.println(
        s"Desugared ${succeeded.length}/${contexts.length} files successfully"
      )
      _ <- IO.blocking {
        val updatedCmds = succeeded.map { cmd =>
          val desugaredFile =
            cmd.file.replaceFirst("\\.[a-zA-Z0-9]+$", ".desugared.c")
          val updatedArgs =
            cmd.arguments.map(_.replace(cmd.file, desugaredFile))
          cmd.copy(file = desugaredFile, arguments = updatedArgs)
        }
        val jsonPath = workingDir / "compile_commands.json"
        os.write.over(jsonPath, updatedCmds.asJson.spaces2)
      }
    } yield (desugarWall, records)).timed.map {
      case (buildTime, (desugarWall, records)) =>
        BuildMetrics(
          buildMs = buildTime.toMillis.toDouble,
          desugarTotalTime = Some(desugarWall.toMillis.toDouble),
          desugaredFiles = Some(records)
        )
    }
  }

  def getCompileCommands(
      appConfig: AppConfig,
      spec: ProgramSpecification
  ): IO[List[CompileCommand]] = {
    IO.blocking {
      val workingDir = os.Path(appConfig.sharedPath) / os.RelPath(spec.rootDir)

      os.proc("make", "clean")
        .call(
          cwd = workingDir,
          check = false,
          stdout = os.Inherit,
          stderr = os.Inherit
        ): Unit

      os.proc("make", "oldconfig")
        .call(
          cwd = workingDir,
          check = false,
          stdout = os.Inherit,
          stderr = os.Inherit
        ): Unit

      os.proc("bear", "make")
        .call(
          cwd = workingDir,
          check = false,
          stdout = os.Inherit,
          stderr = os.Inherit
        ): Unit

      val jsonPath = workingDir / "compile_commands.json"
      if (!os.exists(jsonPath) || os.size(jsonPath) < 50)
        throw new RuntimeException(
          s"Bear failed to generate a valid compile_commands.json file"
        )

      jsonPath
    }.flatMap(jsonPath => CompileCommands.parse(jsonPath))
  }

  def deduplicate(alarms: List[TransformationAlarm])
      : List[TransformationAlarm] = {
    alarms.par.groupBy(al =>
      (
        al.sanitizedDescription,
        al.lineInputFile,
        al.originalAlarm.fileLocation,
        al.originalAlarm.alarmType
      )
    ).values.flatMap(groupedAlarms =>
      List(groupedAlarms.reduce { (a, b) =>
        val merged = a.presenceCondition || b.presenceCondition
        a.copy(
          presenceCondition = merged,
          model = merged.getModel,
          feasible = merged.isSatisfiable
        )
      })
    ).filter(t => t.lineInputFile.isDefined).toList
  }

  def exportAlarms(appConfig: AppConfig, alarms: List[Alarm]): IO[Unit] =
    IO.blocking {
      val destPath = os.Path(appConfig.resultsDir)
      if (!os.exists(destPath)) os.makeDir.all(destPath)
      val targetFile = destPath / "results.json"
      os.write.over(targetFile, alarms.asJson.spaces2, createFolders = true)
    }
}
