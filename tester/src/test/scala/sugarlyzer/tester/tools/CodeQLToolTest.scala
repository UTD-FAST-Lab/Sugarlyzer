package sugarlyzer.tester.tools

import munit.FunSuite
import io.circe.jawn.decode
import sugarlyzer.tester.parsing.CompileCommand

class CodeQLToolTest extends FunSuite {

  val root = os.Path("/workspace/prog")

  val sarif = """{
    "version": "2.1.0",
    "runs": [{
      "tool": {"driver": {"name": "CodeQL"}},
      "results": [
        {
          "ruleId": "cpp/uninitialized-local",
          "message": {"text": "The variable x may not be initialized."},
          "locations": [{"physicalLocation": {
            "artifactLocation": {"uri": "src/a%20b.c", "uriBaseId": "%SRCROOT%"},
            "region": {"startLine": 12, "startColumn": 3}
          }}, {"physicalLocation": {
            "artifactLocation": {"uri": "src/other.c"},
            "region": {"startLine": 99}
          }}]
        },
        {
          "ruleId": "cpp/missing-check-scanf",
          "message": {"text": "unchecked"},
          "locations": [{"physicalLocation": {
            "artifactLocation": {"uri": "file:///usr/include/stdio.h"},
            "region": {"startLine": 5}
          }}]
        },
        {
          "ruleId": "cpp/no-location",
          "message": {"text": "nowhere"}
        }
      ]
    }]
  }"""

  test("normalizeAlarms: primary location, relative and file: URIs") {
    val log    = decode[SarifLog](sarif).fold(e => fail(e.toString), identity)
    val alarms = CodeQLTool.normalizeAlarms(root, log)
    assertEquals(
      alarms,
      List(
        ToolAlarm(
          "cpp/uninitialized-local",
          "The variable x may not be initialized.",
          "/workspace/prog/src/a b.c",
          12
        ),
        ToolAlarm(
          "cpp/missing-check-scanf",
          "unchecked",
          "/usr/include/stdio.h",
          5
        )
      )
    )
  }

  test("buildScriptFor: replays commands with output sent to /dev/null") {
    val script = CodeQLTool.buildScriptFor(
      List(
        CompileCommand(
          directory = "/workspace/prog",
          file = "it's.c",
          output = Some("x.o"),
          arguments = List("gcc", "-c", "-DX=1", "-o", "x.o", "", "it's.c")
        )
      )
    )
    assertEquals(
      script,
      "#!/bin/bash\n" +
        "(cd '/workspace/prog' && 'gcc' '-c' '-DX=1' 'it'\\''s.c' '-o' '/dev/null')" +
        " || echo 'compile failed: its.c' >&2\n" +
        "exit 0\n"
    )
  }
}
