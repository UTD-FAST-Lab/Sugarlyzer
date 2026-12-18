package sugarlyzer.tester.tools

import sugarlyzer.models.ProgramSpecification

import cats.effect.{IO}
import sugarlyzer.common.Config.Tool
import sugarlyzer.tester.sugarc.PresenceCondition

case class ToolAlarm(
    alarmType: String,
    description: String,
    fileLocation: String,
    line: Int
)

sealed trait StrategyAlarm {
  def originalAlarm: ToolAlarm
}

case class ProductAlarm(
    originalAlarm: ToolAlarm,
    configFiles: List[String],
    presenceCondition: PresenceCondition,
    model: String,
    numConfigs: List[Int]
) extends StrategyAlarm

case class TransformationAlarm(
    originalAlarm: ToolAlarm,
    originalFile: String,
    sanitizedDescription: String,
    lineInputFile: Option[(Int, Int)],
    presenceCondition: PresenceCondition,
    model: String,
    feasible: Boolean
) extends StrategyAlarm

object FileStatus {
  val Ok      = "ok"
  val Failed  = "failed"
  val Timeout = "timeout"
  val Unknown = "unknown"
  val Skipped = "skipped"
}

/** Outcome of the tool on one input file (one compile command / bitcode file) */
case class FileAnalysis(
    file: String,
    status: String,
    // None when the tool only reports a whole-project time (e.g. Infer)
    timeSeconds: Option[Double],
    exitCode: Option[Int],
    alarms: Int
)

/** Everything one invocation of a tool produced */
case class ToolRun(
    alarms: List[ToolAlarm],
    files: List[FileAnalysis]
)

trait AnalysisTool {
  def name(): String
  def run(spec: ProgramSpecification): IO[ToolRun]
}

object AnalysisTool {
  def apply(tool: Tool): AnalysisTool = tool match {
    case Tool.INFER    => InferTool
    case Tool.CLANG    => ClangTool
    case Tool.PHASAR   => PhasarTool
    case Tool.CPPCHECK => CppcheckTool
    case Tool.FRAMAC   => FramaCTool
    case Tool.CODEQL   => CodeQLTool
  }
}
