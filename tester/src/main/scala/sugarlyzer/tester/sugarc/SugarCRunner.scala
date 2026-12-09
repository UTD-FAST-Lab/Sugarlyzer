package sugarlyzer.tester.sugarc

import cats.effect.IO
import os.Path
import java.io.File
import com.typesafe.scalalogging.Logger
import sugarlyzer.util.CommandBuilder
import cats.implicits.*
import scala.concurrent.duration.*
import java.util.concurrent.TimeoutException
import scala.util.matching.Regex
import com.microsoft.z3.Context
import sugarlyzer.tester.tools.{FileStatus, ToolAlarm}
import scala.util.Using
import scala.util.control.NonFatal
import com.microsoft.z3.Status
object SugarCRunner {

  val logger = Logger[SugarCRunner.type]

  private def getTempFile(): IO[Path] =
    IO.blocking(os.temp())

  private def writeToFile(file: Path, content: Iterable[String]): IO[Unit] =
    IO.blocking(os.write(file, content))

  /** Builds the command for desugaring, exposed for testing */
  private[sugarc] def buildDesugarCommand(
      fileToDesugar: Path,
      rsFileOpt: Option[Path],
      noStdLibs: Boolean,
      keepMem: Boolean,
      makeMain: Boolean,
      restrict: Boolean = false,
      includedFiles: Iterable[Path],
      includedDirectories: Iterable[Path],
      commandLineDeclarations: Iterable[String]
  ): CommandBuilder = {
    val allIncludedFiles = rsFileOpt.toSeq ++ includedFiles

    var cmd = CommandBuilder(
      program = "java"
    ).args(
      "-Djava.library.path=/opt/z3/bin",
      "-Xmx32g",
      "superc.SugarC",
      "-showActions",
      "-useBDD"
    ).args(
      allIncludedFiles.flatMap(p => Seq("-include", p.toString())).toSeq*
    ).args(
      includedDirectories.flatMap(p => Seq("-I", p.toString())).toSeq*
    ).args(
      commandLineDeclarations.toSeq*
    )

    if noStdLibs then cmd = cmd.arg("-nostdinc")
    if keepMem then cmd = cmd.arg("-keep-mem")
    if makeMain then cmd = cmd.arg("-make-main")
    if restrict then cmd = cmd.args("-restrictConfigToPrefix", "KGENMACRO_")
    cmd = cmd.args(fileToDesugar.toString)
    logger.debug(s"Sugarc cmd is ${cmd.show}")
    cmd.in(File(fileToDesugar.toURI).getParentFile())
  }

  /** Computes the output file path for a desugared file */
  private[sugarc] def getOutputPath(fileToDesugar: Path): Path =
    fileToDesugar / os.up / (fileToDesugar.baseName + ".desugared.c")

  /** Desugars a file; a failure says why: Left(FileStatus.Timeout | FileStatus.Failed) */
  def desugarFile(
      fileToDesugar: Path,
      logFile: Path,
      recommendedSpace: Option[Iterable[String]] = None,
      noStdLibs: Boolean = true,
      keepMem: Boolean = true,
      makeMain: Boolean = true,
      restrict: Boolean = false,
      includedFiles: Iterable[Path] = Seq(),
      includedDirectories: Iterable[Path] = Seq(),
      commandLineDeclarations: Iterable[String] = Nil
  ): IO[Either[String, (CommandBuilder.ResultFile, CommandBuilder.LogFile)]] = {
    val recommendedSpaceFileIO: IO[Option[Path]] = recommendedSpace match {
      case Some(rs) =>
        for {
          fi <- getTempFile()
          _  <- writeToFile(fi, rs)
        } yield Some(fi)
      case None => IO.pure(None)
    }

    val run = recommendedSpaceFileIO.flatMap { rsFileOpt =>
      val cmd = buildDesugarCommand(
        fileToDesugar,
        rsFileOpt,
        noStdLibs,
        keepMem,
        makeMain,
        restrict,
        includedFiles,
        includedDirectories,
        commandLineDeclarations
      )
      cmd.runWithFileRedirects(
        getOutputPath(fileToDesugar),
        logFile,
        Some(10.minutes)
      )
    }

    run.map(Right(_)).recover {
      case _: TimeoutException =>
        logger.warn(s"Desugaring timed out for $fileToDesugar")
        Left(FileStatus.Timeout)
      case NonFatal(e) =>
        logger.warn(s"Desugaring failed for $fileToDesugar: ${e.getMessage}")
        Left(FileStatus.Failed)
    }
  }

  def mapLineNumber(
      alarm: ToolAlarm,
      file: Path
  ): Option[(Int, Int)] = {
    val lines = os.read(file).split("\n").toList
    if (alarm.line < 1 || alarm.line > lines.length) {
      logger.warn(s"Line ${alarm.line} is outside $file, can't map it")
      return None
    }
    val line       = lines(alarm.line - 1)
    val rangeRegex = """(?:.*)// L(.*):L(.*)$""".r
    val lineRegex  = """(?:.*)// L(.*)$""".r
    line match {
      case rangeRegex(start, end) =>
        logger.debug(s"Mapped line ${alarm.line} to range $start-$end")
        Some((start.toInt, end.toInt))
      case lineRegex(num) =>
        logger.debug(s"Mapped line ${alarm.line} to line $num")
        Some((num.toInt, num.toInt))
      case _ =>
        logger.warn(
          s"Couldn't map line ${alarm.line} in file $file ($line), defaulting to original line"
        )
        None
    }
  }
  def findPresenceCondition(
      alarm: ToolAlarm,
      file: Path
  ): PresenceCondition = {
    // Open the file
    var results = List.empty[String]
    val lines   = os.read(file).split("\n").toList
    // Find the line with the alarm
    val alarmLine    = math.min(alarm.line, lines.length)
    var counter      = 0
    val regex: Regex = raw"if \((__static_condition_default_\d+)\(\)\).*".r

    // Walk backwards from the line before the alarm line.
    // We skip the alarm line itself because it may contain a closing }
    // that belongs to an enclosing block (e.g. `malloc(...); }`), which
    // would incorrectly offset the brace counter.
    for {
      i <- (alarmLine - 2) to 0 by -1
    } do {
      val line = lines(i)
      counter -= line.count(_ == '{')
      counter += line.count(_ == '}')
      if counter < 0 then {
        line match {
          case regex(condition) =>
            logger.debug(
              s"Found presence condition for alarm at line ${alarmLine} at line " + i
            )
            results = condition :: results
          case _ =>
        }
        counter = 0
      }
    }
    // For each presence condition, parse the actual condition expression
    val conditionRegex: Regex =
      """__static_condition_renaming\(\"(.*)\", \"(.*)\"\);""".r

    Using.resource(new Context()) { ctx =>
      val exprs = for {
        r <- results
        l <- lines.filter(_.contains(s"__static_condition_renaming(\"$r\""))
        expr <- l match {
          case conditionRegex(oldName, newName) =>
            logger.debug(
              s"Found renamed presence condition: $oldName -> $newName"
            )
            Some(PresenceConditionParser.parse(ctx, newName))
          case _ =>
            logger.debug("Couldn't match regular expression")
            None
        }
      } yield expr
      val combined = exprs match {
        case Nil      => ctx.mkTrue()
        case e :: Nil => e
        case _        => ctx.mkAnd(exprs*)
      }

      val solver = ctx.mkSolver()
      solver.add(combined)
      var configs = Set.empty[Map[String, String]]

      while (solver.check() == Status.SATISFIABLE) {
        val model = solver.getModel
        val decls = model.getConstDecls

        val config = decls.map { d =>
          d.getName.toString -> model.getConstInterp(d).toString
        }.toMap

        configs = configs + config

        val blockClauses = decls.map { d =>
          ctx.mkEq(ctx.mkConst(d.getName, d.getRange), model.getConstInterp(d))
        }

        if (blockClauses.nonEmpty) {
          solver.add(ctx.mkNot(ctx.mkAnd(blockClauses*)))
        } else {
          solver.add(ctx.mkFalse())
        }
      }

      PresenceCondition(configs)

    }
  }
}
