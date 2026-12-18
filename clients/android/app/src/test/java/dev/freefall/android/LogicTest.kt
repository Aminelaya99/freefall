package dev.freefall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun el(
    id: Int,
    text: String = "",
    desc: String = "",
    box: Box = Box(0, 0, 100, 100),
    editable: Boolean = false,
    password: Boolean = false,
    focused: Boolean = false,
) = UiElement(id, if (editable) "EditText" else "Button", text, desc, "", "", box, !editable, editable, false, false, false, password, focused)

class ProtocolTest {
    @Test fun parsesFlatAndNestedActions() {
        assertEquals(Action.Tap(3, null, null), Protocol.parse("""{"thought":"x","action":{"type":"tap","id":3}}""").action)
        assertEquals(Action.Tap(null, 10, 20), Protocol.parse("""{"action":"tap","x":10,"y":20}""").action)
        assertEquals(Action.Type(5, "hi", true), Protocol.parse("""{"action":{"type":"type","id":5,"text":"hi","submit":true}}""").action)
        assertEquals(Action.Global("back"), Protocol.parse("""{"action":{"type":"back"}}""").action)
        assertEquals(Action.OpenApp("WhatsApp"), Protocol.parse("""{"action":{"type":"open_app","name":"WhatsApp"}}""").action)
        assertEquals(Action.Done("تم"), Protocol.parse("""{"action":{"type":"done","answer":"تم"}}""").action)
    }

    @Test fun findsJsonInsideProseAndFences() {
        val reply = "Sure!\n```json\n{\"thought\": \"tap {it}\", \"action\": {\"type\": \"scroll\", \"direction\": \"up\"}}\n```"
        val step = Protocol.parse(reply)
        assertEquals("tap {it}", step.thought)
        assertEquals(Action.Scroll("up", null), step.action)
    }

    @Test fun badRepliesSayWhy() {
        for ((reply, why) in listOf(
            "no json here" to "no JSON",
            """{"action":{"type":"fly"}}""" to "unknown action",
            """{"action":{"type":"tap"}}""" to "id",
            """{"action":{"type":"scroll","direction":"sideways"}}""" to "direction",
        )) {
            try {
                Protocol.parse(reply)
                throw AssertionError("parsed $reply")
            } catch (e: IllegalArgumentException) {
                assertTrue("${e.message} should mention $why", e.message!!.contains(why))
            }
        }
    }

    @Test fun elementAtPicksTheSmallest() {
        val big = el(1, box = Box(0, 0, 1000, 1000))
        val small = el(2, box = Box(100, 100, 200, 200))
        assertEquals(2, Protocol.elementAt(listOf(big, small), 150, 150)!!.id)
        assertNull(Protocol.elementAt(listOf(small), 5000, 5000))
    }

    @Test fun passwordTextNeverReachesTheModel() {
        val line = el(1, text = "hunter2", editable = true, password = true).line()
        assertFalse(line.contains("hunter2"))
        assertTrue(line.contains("password"))
    }
}

class SafetyTest {
    private val send = el(1, desc = "Send")
    private val ok = el(2, text = "Next")
    private val pw = el(3, editable = true, password = true)
    private val field = el(4, editable = true, focused = true)

    @Test fun riskyWordsInManyLanguages() {
        for (w in listOf("Send", "Pay now", "Supprimer", "إرسال", "صيفط", "Delete account", "Place order")) {
            assertTrue(w, Safety.riskyWord(w) != null)
        }
        for (w in listOf("Next", "Postcode", "Search", "Callback settings")) {
            assertNull(w, Safety.riskyWord(w))
        }
    }

    @Test fun riskyTapsAskEvenWhenActing() {
        assertTrue(Safety.check(Action.Tap(1, null, null), listOf(send, ok), Mode.ACT, "com.whatsapp") is Verdict.Confirm)
        assertEquals(Verdict.Allow, Safety.check(Action.Tap(2, null, null), listOf(send, ok), Mode.ACT, "com.whatsapp"))
        // A raw point on the Send button is the same step.
        assertTrue(Safety.check(Action.Tap(null, 50, 50), listOf(send), Mode.ACT, "com.whatsapp") is Verdict.Confirm)
    }

    @Test fun askModeConfirmsEveryStep() {
        assertTrue(Safety.check(Action.Tap(2, null, null), listOf(ok), Mode.ASK_EACH, "x") is Verdict.Confirm)
        assertEquals(Verdict.Allow, Safety.check(Action.Done("ok"), listOf(ok), Mode.ASK_EACH, "x"))
    }

    @Test fun passwordsAndMissingElementsAreRefused() {
        assertTrue(Safety.check(Action.Type(3, "secret", false), listOf(pw), Mode.ACT, "x") is Verdict.Refuse)
        assertTrue(Safety.check(Action.Tap(99, null, null), listOf(ok), Mode.ACT, "x") is Verdict.Refuse)
        assertTrue(Safety.check(Action.Type(null, "hi", true), listOf(field), Mode.ACT, "x") is Verdict.Confirm)
    }

    @Test fun freefallNeverActsInsideItself() {
        assertTrue(Safety.check(Action.Tap(2, null, null), listOf(ok), Mode.ACT, "dev.freefall.android") is Verdict.Refuse)
        assertEquals(Verdict.Allow, Safety.check(Action.Global("home"), listOf(ok), Mode.ACT, "dev.freefall.android"))
    }
}

class AppMatchTest {
    private val apps = listOf("WhatsApp" to "com.whatsapp", "WhatsApp Business" to "com.whatsapp.w4b", "YouTube" to "com.google.android.youtube", "Clock" to "com.google.android.deskclock")

    @Test fun matchesNamesAliasesAndPackages() {
        assertEquals("com.whatsapp", AppMatch.best("whatsapp", apps)!!.second)
        assertEquals("com.whatsapp", AppMatch.best("واتساب", apps)!!.second)
        assertEquals("com.google.android.youtube", AppMatch.best("You Tube", apps)?.second ?: AppMatch.best("youtube", apps)!!.second)
        assertEquals("com.google.android.deskclock", AppMatch.best("horloge", apps)!!.second)
        assertNull(AppMatch.best("Netflix", apps))
    }
}

class ModelsTest {
    @Test fun errorMessagesHideKeys() {
        val msg = ModelClient.errorMessage("""{"error":{"message":"Incorrect API key sk-abcdefghijklmnopqrstuvwxyz123456"}}""")
        assertFalse(msg.contains("abcdefghij"))
        assertTrue(msg.contains("Incorrect API key"))
    }

    @Test fun onlyPrivateHostsMayUsePlainHttp() {
        assertTrue(ModelClient.isPrivateHost("192.168.1.10"))
        assertTrue(ModelClient.isPrivateHost("localhost"))
        assertTrue(ModelClient.isPrivateHost("desktop.local"))
        assertFalse(ModelClient.isPrivateHost("api.openai.com"))
        assertFalse(ModelClient.isPrivateHost("8.8.8.8"))
    }

    @Test fun thePromptListsControlsAndHistory() {
        val t = Prompts.step("open notes", listOf("tap [1] -> tapped"), "com.app", listOf(el(1, text = "Notes")), 720, 1280)
        assertTrue(t.contains("open notes") && t.contains("[1] Button \"Notes\"") && t.contains("720x1280") && t.contains("tap [1]"))
    }
}

class AgentTest {
    private class FakeDevice(private val els: List<UiElement>, private val yes: Boolean = true) : Device {
        val done = mutableListOf<Action>()
        val asked = mutableListOf<String>()
        override fun observe() = Observation("com.app", els, null, 500, 1000, 2.0)
        override fun perform(action: Action, obs: Observation): String { done += action; return "ok" }
        override fun confirm(question: String): Boolean { asked += question; return yes }
        override fun mark(x: Int, y: Int, label: String) {}
        override fun status(text: String) {}
        override val stopped = false
    }

    private fun planner(vararg replies: String): Planner {
        val next = replies.iterator()
        return Planner { _ -> next.next() }
    }

    @Test fun actsUntilDone() {
        val d = FakeDevice(listOf(el(1, text = "Notes")))
        val out = Agent(planner("""{"action":{"type":"tap","id":1}}""", """{"action":{"type":"done","answer":"ok"}}"""), d, Mode.ACT, 10) {}.run("x")
        assertEquals(Outcome.Done("ok"), out)
        assertEquals(listOf<Action>(Action.Tap(1, null, null)), d.done)
    }

    @Test fun dryRunNeverActs() {
        val d = FakeDevice(listOf(el(1)))
        val out = Agent(planner("""{"action":{"type":"tap","id":1}}"""), d, Mode.DRY_RUN, 10) {}.run("x")
        assertTrue(out is Outcome.Planned)
        assertTrue(d.done.isEmpty())
    }

    @Test fun aRefusedConfirmationStops() {
        val d = FakeDevice(listOf(el(1, desc = "Send")), yes = false)
        val out = Agent(planner("""{"action":{"type":"tap","id":1}}"""), d, Mode.ACT, 10) {}.run("x")
        assertEquals(Outcome.Stopped, out)
        assertEquals(1, d.asked.size)
        assertTrue(d.done.isEmpty())
    }

    @Test fun pointsAreScaledToTheScreen() {
        val d = FakeDevice(emptyList())
        Agent(planner("""{"action":{"type":"tap","x":100,"y":200}}""", """{"action":"done"}"""), d, Mode.ACT, 5) {}.run("x")
        assertEquals(Action.Tap(null, 200, 400), d.done.single())
    }

    @Test fun unreadableRepliesGiveUpAfterThree() {
        val d = FakeDevice(emptyList())
        val out = Agent(planner("?", "??", "???"), d, Mode.ACT, 10) {}.run("x")
        assertTrue(out is Outcome.Failed)
    }
}
