package sugarlyzer.tester.strategies

import cats.effect.{IO}

import sugarlyzer.tester.tools.AnalysisTool
import sugarlyzer.common.Config.AppConfig
import sugarlyzer.common.Config.Strategy
import sugarlyzer.models.ProgramSpecification
import sugarlyzer.tester.tools.{StrategyAlarm, ToolRun}
import sugarlyzer.tester.metrics.BuildMetrics

case class AnalysisResult[A](
    alarms: List[A],
    runs: List[ToolRun]
)

trait AnalysisStrategy {
  type Alarm <: StrategyAlarm
  def analyze(
      appConfig: AppConfig,
      spec: ProgramSpecification,
      tool: AnalysisTool
  ): IO[AnalysisResult[Alarm]]

  /** Prepares the workspace and reports how long that took */
  def build(
      appConfig: AppConfig,
      spec: ProgramSpecification
  ): IO[BuildMetrics]
  def deduplicate(alarms: List[Alarm]): List[Alarm]
  def exportAlarms(appConfig: AppConfig, alarms: List[Alarm]): IO[Unit]
}

object AnalysisStrategy {
  def apply(strategy: Strategy): AnalysisStrategy =
    strategy match {
      case Strategy.PRODUCT        => ProductStrategy
      case Strategy.TRANSFORMATION => TransformationStrategy
      case Strategy.FAMILY => throw new RuntimeException("Not implemented yet")
    }
}
