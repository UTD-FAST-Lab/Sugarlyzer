package sugarlyzer.tester.metrics

import cats.effect.IO
import io.circe.generic.auto.*
import io.circe.syntax.*
import io.circe.parser.decode
import com.github.tototoshi.csv.CSVWriter
import sugarlyzer.common.Config.{AppConfig, Strategy}
import sugarlyzer.models.ProgramSpecification
import sugarlyzer.tester.tools.{FileStatus, ToolRun}
import scala.util.control.NonFatal

/** Desugaring outcome for one source file */
case class DesugarRecord(
    file: String,
    status: String,
    timeMs: Double
)

/** What the build phase measured, carried to the analysis phase through the
  * shared workspace since the two phases run in different containers
  */
case class BuildMetrics(
    buildMs: Double,
    desugarTotalTime: Option[Double],
    desugaredFiles: Option[List[DesugarRecord]]
)

/** One row of performance_files.csv: one input file in one sample */
case class FileRecord(
    sample: Option[Int],
    file: String,
    loc: Int,
    desugarStatus: Option[String],
    desugarMs: Option[Double],
    analysisStatus: String,
    analysisSeconds: Option[Double],
    exitCode: Option[Int],
    alarms: Int
)

case class TimingStats(
    count: Int,
    total: Double,
    mean: Double,
    median: Double,
    p90: Double,
    min: Double,
    max: Double
)

case class Coverage(
    // Every .c file in the program's source tree
    sourceFiles: Int,
    sourceLoc: Long,
    // Unique files handed to the strategy (compile database, before desugaring)
    filesAttempted: Int,
    locAttempted: Long,
    // Transformation only
    filesDesugared: Option[Int],
    desugarSuccessPct: Option[Double],
    // Unique files the tool analyzed successfully in at least one sample
    filesAnalyzed: Int,
    locAnalyzed: Long,
    filesFailed: Int,
    filesUnknown: Int,
    analyzedPctOfAttemptedFiles: Double,
    analyzedPctOfAttemptedLoc: Double,
    analyzedPctOfSourceFiles: Double,
    analyzedPctOfSourceLoc: Double
)

case class AlarmCounts(
    raw: Int,
    // After dropping infeasible presence conditions (transformation only)
    feasible: Int,
    deduplicated: Int
)

case class PerformanceReport(
    tool: String,
    program: String,
    strategy: String,
    jobs: Int,
    sampleSize: Option[Int],
    samples: Int,
    startedAt: String,
    coverage: Coverage,
    alarms: AlarmCounts,
    // Per-file analysis seconds over every (sample, file) with a recorded time
    analysisSecondsPerFile: Option[TimingStats],
    desugarMsPerFile: Option[TimingStats],
    // locAnalyzed over the summed per-file analysis time
    analyzedLocPerSecond: Option[Double]
)

object Performance {
  val BuildMetricsFile = "build_metrics.json"
  val ReportFile       = "performance.json"
  val FilesCsv         = "performance_files.csv"

  /** Non-blank physical lines; 0 if the file can't be read */
  def countLoc(file: os.Path): Int =
    try os.read.lines(file).count(_.trim.nonEmpty)
    catch { case NonFatal(_) => 0 }

  /** Relative path of `file` under the first root that contains it */
  def relativize(file: String, roots: Seq[os.Path]): String = {
    val path = scala.util.Try(os.Path(file)).toOption
    path
      .flatMap(p => roots.find(p.startsWith).map(p.relativeTo(_).toString))
      .getOrElse(file)
      .replace(".desugared.c", ".c")
  }

  def writeBuildMetrics(appConfig: AppConfig, m: BuildMetrics): IO[Unit] =
    IO.blocking {
      os.write.over(
        os.Path(appConfig.sharedPath) / BuildMetricsFile,
        m.asJson.spaces2,
        createFolders = true
      )
    }

  def readBuildMetrics(appConfig: AppConfig): IO[Option[BuildMetrics]] =
    IO.blocking {
      val path = os.Path(appConfig.sharedPath) / BuildMetricsFile
      if (os.exists(path)) decode[BuildMetrics](os.read(path)).toOption
      else None
    }

  def stats(values: Seq[Double]): Option[TimingStats] =
    Option.when(values.nonEmpty) {
      val sorted = values.sorted.toVector
      def pct(p: Double) =
        sorted(math.min(
          sorted.length - 1,
          (p * (sorted.length - 1)).round.toInt
        ))
      TimingStats(
        count = sorted.length,
        total = sorted.sum,
        mean = sorted.sum / sorted.length,
        median = pct(0.5),
        p90 = pct(0.9),
        min = sorted.head,
        max = sorted.last
      )
    }

  private def pct(n: Double, d: Double): Double =
    if (d == 0) 0.0 else 100.0 * n / d

  /** One row per (sample, file) the tool was given, plus a row for each file
    * that failed desugaring and so never reached the tool
    */
  def fileRecords(
      appConfig: AppConfig,
      spec: ProgramSpecification,
      runs: List[ToolRun],
      desugaredFiles: Option[List[DesugarRecord]]
  ): List[FileRecord] = {
    val shared = os.Path(appConfig.sharedPath)
    val master = shared / os.RelPath(spec.rootDir)
    // Product samples live in <shared>/<i>/<rootDir>; varbugs samples and
    // transformation use the master source
    def roots(sample: Option[Int]) =
      sample.map(i =>
        shared / i.toString / os.RelPath(spec.rootDir)
      ).toList :+ master
    def loc(file: String) =
      scala.util.Try(os.Path(file.replace(".desugared.c", ".c")))
        .map(countLoc).getOrElse(0)

    val desugared = desugaredFiles.toList.flatten
      .map(d => relativize(d.file, Seq(master)) -> d).toMap

    val analyzed = runs.zipWithIndex.flatMap { (run, i) =>
      val sample = Option.when(appConfig.strategy == Strategy.PRODUCT)(i)
      run.files.map { f =>
        val file = relativize(f.file, roots(sample))
        val d    = if (sample.isEmpty) desugared.get(file) else None
        FileRecord(
          sample = sample,
          file = file,
          loc = loc(f.file),
          desugarStatus = d.map(_.status),
          desugarMs = d.map(_.timeMs),
          analysisStatus = f.status,
          analysisSeconds = f.timeSeconds,
          exitCode = f.exitCode,
          alarms = f.alarms
        )
      }
    }
    val seen = analyzed.map(_.file).toSet
    val notAnalyzed = desugared.toList.collect {
      case (file, d) if !seen(file) =>
        FileRecord(
          sample = None,
          file = file,
          loc = loc(d.file),
          desugarStatus = Some(d.status),
          desugarMs = Some(d.timeMs),
          analysisStatus = FileStatus.Skipped,
          analysisSeconds = None,
          exitCode = None,
          alarms = 0
        )
    }
    analyzed ++ notAnalyzed
  }

  def coverage(
      sourceTree: Map[String, Int],
      records: List[FileRecord],
      desugared: Option[List[DesugarRecord]]
  ): Coverage = {
    val locOf = records.map(r => r.file -> r.loc).toMap
    def loc(files: Set[String]): Long =
      files.toList.map(f => locOf.getOrElse(f, 0).toLong).sum

    val byFile    = records.groupBy(_.file)
    val attempted = byFile.keySet
    val analyzed =
      byFile.collect {
        case (f, rs) if rs.exists(_.analysisStatus == FileStatus.Ok) => f
      }.toSet
    val unknown = byFile.collect {
      case (f, rs)
          if !analyzed(
            f
          ) && rs.exists(_.analysisStatus == FileStatus.Unknown) => f
    }.toSet
    val sourceLoc = sourceTree.values.map(_.toLong).sum
    val desugaredOk =
      desugared.map(_.count(_.status == FileStatus.Ok))

    Coverage(
      sourceFiles = sourceTree.size,
      sourceLoc = sourceLoc,
      filesAttempted = attempted.size,
      locAttempted = loc(attempted),
      filesDesugared = desugaredOk,
      desugarSuccessPct =
        desugared.map(d => pct(d.count(_.status == FileStatus.Ok), d.size)),
      filesAnalyzed = analyzed.size,
      locAnalyzed = loc(analyzed),
      filesFailed = attempted.size - analyzed.size - unknown.size,
      filesUnknown = unknown.size,
      analyzedPctOfAttemptedFiles = pct(analyzed.size, attempted.size),
      analyzedPctOfAttemptedLoc =
        pct(loc(analyzed).toDouble, loc(attempted).toDouble),
      analyzedPctOfSourceFiles = pct(analyzed.size, sourceTree.size),
      analyzedPctOfSourceLoc = pct(loc(analyzed).toDouble, sourceLoc.toDouble)
    )
  }

  /** LOC of every .c file in the program's master source tree */
  def sourceTree(
      appConfig: AppConfig,
      spec: ProgramSpecification
  ): IO[Map[String, Int]] = IO.blocking {
    val root = os.Path(appConfig.sharedPath) / os.RelPath(spec.rootDir)
    if (!os.exists(root)) Map.empty
    else
      os.walk(root)
        .filter(p => p.ext == "c" && !p.last.endsWith(".desugared.c"))
        .map(p => p.relativeTo(root).toString -> countLoc(p))
        .toMap
  }

  def write(
      appConfig: AppConfig,
      report: PerformanceReport,
      records: List[FileRecord]
  ): IO[Unit] =
    IO.blocking {
      val dest = os.Path(appConfig.resultsDir)
      os.write.over(
        dest / ReportFile,
        report.asJson.spaces2,
        createFolders = true
      )

      val writer = CSVWriter.open((dest / FilesCsv).toIO)
      try {
        writer.writeRow(List(
          "sample",
          "file",
          "loc",
          "desugar_status",
          "desugar_ms",
          "analysis_status",
          "analysis_seconds",
          "exit_code",
          "alarms"
        ))
        records.sortBy(r => (r.sample.getOrElse(-1), r.file)).foreach { r =>
          writer.writeRow(List(
            r.sample.fold("")(_.toString),
            r.file,
            r.loc,
            r.desugarStatus.getOrElse(""),
            r.desugarMs.fold("")(_.toString),
            r.analysisStatus,
            r.analysisSeconds.fold("")(_.toString),
            r.exitCode.fold("")(_.toString),
            r.alarms
          ))
        }
      } finally writer.close()
    }
}
