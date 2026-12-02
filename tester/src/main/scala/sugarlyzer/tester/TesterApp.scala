package sugarlyzer.tester

import cats.effect.{IOApp, IO, ExitCode}
import ch.qos.logback.classic.{Level, Logger}
import org.slf4j.LoggerFactory
import scopt.OParser
import sugarlyzer.common.Config

import sugarlyzer.common.Config.{Phase, Strategy}
import cats.syntax.all.*
import sugarlyzer.models.ProgramFactory
import sugarlyzer.tester.tools.{AnalysisTool, FileStatus}
import sugarlyzer.tester.metrics.{
  AlarmCounts,
  Performance,
  PerformanceReport
}
import sugarlyzer.tester.strategies.AnalysisStrategy

object TesterApp extends IOApp {

  override def run(args: List[String]): IO[ExitCode] = {
    OParser.parse(Config.parser, args, Config.AppConfig()) match {
      case Some(config) =>
        for {
          // Raise the root log level when --verbose is passed
          _ <- IO.whenA(config.debug)(IO {
            LoggerFactory
              .getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
              .asInstanceOf[Logger]
              .setLevel(Level.DEBUG)
          })
          // Load the spec from specific program configuration file
          spec <- ProgramFactory.load(config.program)
          // Get the strategy object
          strategy <- IO(AnalysisStrategy(config.strategy))
          _        <- IO.println(s"[TESTER] Configuration: $config")
          _ <- {
            // Run the specific phase of the program
            config.phase match {
              /* Build phase to create the shared directory, build the
               * base/master source. Basically every prereq for running the tool */
              case Phase.BUILD =>
                for {
                  _ <- IO.println("[TESTER] Running build logic...")
                  buildMetrics <- strategy.build(config, spec)
                  _ <- IO.println(
                    s"Build time: ${buildMetrics.buildMs.toLong} ms"
                  )
                  _ <- buildMetrics.desugarTotalTime.traverse_(ms =>
                    IO.println(s"Desugaring time: ${ms.toLong} ms")
                  )
                  _ <- Performance.writeBuildMetrics(config, buildMetrics)
                } yield ExitCode.Success
              case Phase.ANALYZE =>
                for {
                  _ <- IO.println("[TESTER] Running analysis logic...")
                  // Get the tools object and run the analysis
                  tool <- IO(AnalysisTool(config.tool))
                  startedAt           = java.time.Instant.now().toString
                  analysis_start_time = System.currentTimeMillis()
                  result <- strategy.analyze(
                    config,
                    spec,
                    tool
                  )
                  alarms            = result.alarms
                  analysis_end_time = System.currentTimeMillis()
                  _ <- IO.println(s"[TESTER] Found ${alarms.length} alarms")
                  _ <- IO.println(
                    "Analysis time: " + (analysis_end_time - analysis_start_time) + " ms"
                  )
                  deduplicated_start_time = System.currentTimeMillis()
                  deduplicated_alarms <- IO(strategy.deduplicate(alarms))
                  deduplicated_end_time = System.currentTimeMillis()
                  _ <- IO.println(
                    "Deduplication time: " + (deduplicated_end_time - deduplicated_start_time) + " ms"
                  )
                  _ <- IO.println(
                    s"[TESTER] deduplicated (length: ${deduplicated_alarms.length})"
                  )

                  _ <- strategy.exportAlarms(config, deduplicated_alarms)
                  buildMetrics <- Performance.readBuildMetrics(config)
                  sourceTree   <- Performance.sourceTree(config, spec)
                  desugaredFiles = buildMetrics.flatMap(_.desugaredFiles)
                  records <- IO.blocking(
                    Performance.fileRecords(
                      config,
                      spec,
                      result.runs,
                      desugaredFiles
                    )
                  )
                  report = PerformanceReport(
                    tool = config.tool.toString.toLowerCase,
                    program = spec.name,
                    strategy = config.strategy.toString.toLowerCase,
                    jobs = config.jobs,
                    sampleSize =
                      Option.when(config.strategy == Strategy.PRODUCT)(
                        config.sampleSize
                      ),
                    samples = result.runs.length,
                    startedAt = startedAt,
                    coverage = Performance.coverage(
                      sourceTree,
                      records,
                      desugaredFiles
                    ),
                    alarms = AlarmCounts(
                      raw = result.runs.map(_.alarms.length).sum,
                      feasible = alarms.length,
                      deduplicated = deduplicated_alarms.length
                    ),
                    analysisSecondsPerFile =
                      Performance.stats(records.flatMap(_.analysisSeconds)),
                    desugarMsPerFile = Performance.stats(
                      desugaredFiles.toList.flatten.map(_.timeMs)
                    ),
                    analyzedLocPerSecond = {
                      val ok = records.filter(_.analysisStatus == FileStatus.Ok)
                      val secs = ok.flatMap(_.analysisSeconds).sum
                      Option.when(
                        secs > 0 && ok.forall(_.analysisSeconds.isDefined)
                      )(
                        ok.map(_.loc.toDouble).sum / secs
                      )
                    }
                  )
                  _ <- Performance.write(config, report, records)
                  _ <- IO.println(
                    s"[TESTER] Analyzed ${report.coverage.filesAnalyzed}/${report.coverage.filesAttempted} files " +
                      f"(${report.coverage.analyzedPctOfAttemptedLoc}%.1f%% of attempted LOC); " +
                      s"wrote ${Performance.ReportFile} and ${Performance.FilesCsv}"
                  )
                } yield ExitCode.Success
            }
          }
        } yield ExitCode.Success
      case None => IO(ExitCode.Error)
    }
  }
}
