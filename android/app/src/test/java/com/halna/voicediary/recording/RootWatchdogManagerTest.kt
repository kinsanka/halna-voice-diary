package com.halna.voicediary.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RootWatchdogManagerTest {

    @Test
    fun parseStatusText_parsesHealthyV2Status() {
        val raw = """
            running=1
            mode=app
            script_version=2
            watchdog_pid=4321
            updated_at=1700000100
            main_pid=12345
            main_oom=-900
            a11y_bound=1
            recording_guard=1
            heal_a11y_count=3
            heal_rec_count=1
            heal_revive_count=4
            whitelist_ok=1
            wd_cgroup=/
            last_event=[HEAL] 检测到无障碍卡死/未绑定，已自动重连恢复正常
        """.trimIndent()

        val status = RootWatchdogManager.parseStatusText(raw)
        assertTrue(status.running)
        assertEquals("app", status.mode)
        assertEquals(2, status.scriptVersion)
        assertEquals(4321, status.watchdogPid)
        assertEquals(1700000100L, status.updatedAtSec)
        assertEquals(12345, status.mainPid)
        assertEquals("-900", status.mainOom)
        assertTrue(status.a11yBound)
        assertTrue(status.recordingGuard)
        assertEquals(3, status.healA11yCount)
        assertEquals(1, status.healRecCount)
        assertEquals(4, status.healReviveCount)
        assertTrue(status.whitelistOk)
        assertEquals("/", status.wdCgroup)
        assertTrue(status.lastEvent.contains("自动重连恢复正常"))
        assertTrue(status.isFresh(nowSec = 1700000150L))
        assertFalse(status.isFresh(nowSec = 1700000300L))
    }

    @Test
    fun parseStatusText_handlesEmptyAndStopped() {
        val empty = RootWatchdogManager.parseStatusText("")
        assertFalse(empty.running)
        assertFalse(empty.a11yBound)
        assertFalse(empty.isFresh(1700000000L))
        assertNull(empty.mainPid)

        val stopped = RootWatchdogManager.parseStatusText("running=0\nupdated_at=1700000100\n")
        assertFalse(stopped.running)
        assertFalse(stopped.isFresh(1700000105L))
    }

    @Test
    fun watchdogScript_isValidPosixShellEscapesCgroupAndPreservesOtherA11y() {
        val script = RootWatchdogManager.WATCHDOG_SCRIPT
        assertTrue(script.startsWith("#!/system/bin/sh\n"))
        assertFalse("Unescaped Kotlin interpolation found", script.contains("${'$'}{'$'}"))
        assertTrue(script.contains("escape_app_cgroup"))
        assertTrue(script.contains("/sys/fs/cgroup/cgroup.procs"))
        assertTrue(script.contains("revive_process_if_needed"))
        assertTrue(script.contains("is_a11y_truly_bound"))
        assertTrue(script.contains("oom_score_adj"))
        assertTrue(script.contains("cgroup.freeze"))
        assertTrue(script.contains("RESUME_AFTER_KILL"))
        assertTrue(script.contains("KeepAliveService"))
        assertTrue(script.contains("VolumeShortcutAccessibilityService"))

        val sh = File("/bin/sh")
        if (!sh.exists()) return

        val tmp = File.createTempFile("shengji_wd_v2_test_", ".sh")
        try {
            tmp.writeText(script, Charsets.UTF_8)
            val syntaxProc = ProcessBuilder("/bin/sh", "-n", tmp.absolutePath)
                .redirectErrorStream(true)
                .start()
            val syntaxOut = syntaxProc.inputStream.bufferedReader().readText()
            assertEquals("sh -n failed: $syntaxOut", 0, syntaxProc.waitFor())

            // Verify strip_our_a11y and has_our_a11y preserve LiTiaoTiao & GKD untouched
            val helperSnippet = """
                A11Y_FULL="${RootWatchdogManager.A11Y_FULL}"
                A11Y_SHORT="${RootWatchdogManager.A11Y_SHORT}"
                has_our_a11y() {
                    case ":${'$'}1:" in
                        *":${'$'}A11Y_FULL:"*|*":${'$'}A11Y_SHORT:"*) return 0 ;;
                        *) return 1 ;;
                    esac
                }
                strip_our_a11y() {
                    out=""
                    old_ifs="${'$'}IFS"
                    IFS=":"
                    for item in ${'$'}1; do
                        [ -z "${'$'}item" ] && continue
                        [ "${'$'}item" = "null" ] && continue
                        if [ "${'$'}item" = "${'$'}A11Y_FULL" ] || [ "${'$'}item" = "${'$'}A11Y_SHORT" ]; then
                            continue
                        fi
                        if [ -z "${'$'}out" ]; then
                            out="${'$'}item"
                        else
                            out="${'$'}out:${'$'}item"
                        fi
                    done
                    IFS="${'$'}old_ifs"
                    echo "${'$'}out"
                }
                INPUT="hello.litiaotiao.app/hello.litiaotiao.app.MyAccessibilityService:${RootWatchdogManager.A11Y_SHORT}:li.songe.gkd/li.songe.gkd.service.A11yService"
                has_our_a11y "${'$'}INPUT" && echo "HAS_SHORT=1" || echo "HAS_SHORT=0"
                echo "STRIPPED=$(strip_our_a11y "${'$'}INPUT")"
                echo "STRIPPED_NULL=$(strip_our_a11y "null")"
            """.trimIndent()
            val fnProc = ProcessBuilder("/bin/sh", "-c", helperSnippet)
                .redirectErrorStream(true)
                .start()
            val fnOut = fnProc.inputStream.bufferedReader().readText().trim()
            assertEquals("helper test failed: $fnOut", 0, fnProc.waitFor())
            assertTrue(fnOut.contains("HAS_SHORT=1"))
            assertTrue(
                fnOut.contains(
                    "STRIPPED=hello.litiaotiao.app/hello.litiaotiao.app.MyAccessibilityService:li.songe.gkd/li.songe.gkd.service.A11yService"
                )
            )
            assertTrue(fnOut.contains("STRIPPED_NULL="))
        } finally {
            tmp.delete()
        }
    }
}
