package com.transformer.slt

import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.junit.runners.Parameterized.Parameters

import java.nio.file.Path

/** Every sqllogictest script under `src/test/slt`, each query under the
  * baseline and the logical optimizer's passes run otherwise than together
  * ([[Modes.Passes]], plans/testing/29, W7): `JoinOrder` alone, and the three
  * passes with each left out in turn, every run printing what the baseline
  * printed. `slt_test` runs the other modes; this is a target of its own, as
  * `slt_test` was past half its timeout under load. */
@RunWith(classOf[Parameterized])
class SltPassesTest(name: String, path: Path) {

  @Test def scriptPassesEveryPassMode(): Unit = SltTest.check(name, path, Modes.Passes, againstPostgres = false)
}

object SltPassesTest {

  @Parameters(name = "{0}")
  def scripts(): java.util.Collection[Array[AnyRef]] = SltTest.scripts()
}
