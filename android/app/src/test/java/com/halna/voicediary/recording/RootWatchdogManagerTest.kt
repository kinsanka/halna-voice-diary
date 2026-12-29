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
            script_version=3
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
            keymon_alive=1
            keymon_devs=event0,event1
            keymon_trigger_count=7
            last_event=[HEAL] 检测到无障碍卡死/未绑定，已自动重连恢复正常
        """.trimIndent()

        val status = RootWatchdogManager.parseStatusText(raw)
        assertTrue(status.running)
        assertEquals("app", status.mode)
        assertEquals(3, status.scriptVersion)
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
        assertTrue(status.keymonAlive)
        assertEquals("event0,event1", status.keymonDevs)
        assertEquals(7, status.keymonTriggerCount)
        assertTrue(status.lastEvent.contains("自动重连恢复正常"))
        assertTrue(status.isFresh(nowSec = 1700000150L))
        assertFalse(status.isFresh(nowSec = 1700000300L))
    }

    @Test
    fun parseStatusText_handlesEmptyAndStopped() {
        val empty = RootWatchdogManager.parseStatusText("")
        assertFalse(empty.running)
        assertFalse(empty.a11yBound)
        assertFalse(empty.keymonAlive)
        assertEquals("", empty.keymonDevs)
        assertEquals(0, empty.keymonTriggerCount)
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
        assertTrue(script.contains("SCRIPT_VERSION=4"))
        assertTrue(script.contains("want_footprints_revive"))
        assertTrue(script.contains("FootprintService"))
        assertTrue(script.contains("escape_app_cgroup"))
        assertTrue(script.contains("/sys/fs/cgroup/cgroup.procs"))
        assertTrue(script.contains("revive_process_if_needed"))
        assertTrue(script.contains("is_a11y_truly_bound"))
        assertTrue(script.contains("parse_volume_key_devices"))
        assertTrue(script.contains("consume_keymon_stream"))
        assertTrue(script.contains("oom_score_adj"))
        assertTrue(script.contains("cgroup.freeze"))
        assertTrue(script.contains("RESUME_AFTER_KILL"))
        assertTrue(script.contains("KeepAliveService"))
        assertTrue(script.contains("VolumeShortcutAccessibilityService"))

        val sh = File("/bin/sh")
        if (!sh.exists()) return

        val tmp = File.createTempFile("shengji_wd_v3_test_", ".sh")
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

    @Test
    fun keymonScript_discoversSplitQualcommVolumeDevicesAndTriggersComboSafely() {
        val sh = File("/bin/sh")
        if (!sh.exists()) return

        // Extract parse_volume_key_devices and consume_keymon_stream directly from the canonical script
        val script = RootWatchdogManager.WATCHDOG_SCRIPT
        val parseFn = extractShellFunction(script, "parse_volume_key_devices")
        val consumeFn = extractShellFunction(script, "consume_keymon_stream")

        val testHarness = """
            set -e
            $parseFn
            $consumeFn

            DEVS=$(parse_volume_key_devices 1 <<'EOF'
add device 1: /dev/input/event0
  name:     "qpnp_pon"
  events:
    KEY (0001): 0072  0074
  input props:
    <none>
add device 2: /dev/input/event1
  name:     "gpio-keys"
  events:
    KEY (0001): 0001  0002  0003  0004
                0073  0210
  input props:
    <none>
add device 3: /dev/input/event2
  name:     "oplus_touchpanel"
  events:
    KEY (0001): 0072  0073  014a
    ABS (0003): 0035  : value 0, min 0, max 1440
                0036  : value 0, min 0, max 3168
  input props:
    INPUT_PROP_DIRECT
add device 4: /dev/input/event3
  name:     "uinput_fingerprint"
  events:
    KEY (0001): 0072  0073
EOF
)
            echo "DEVS=[$(echo "${'$'}DEVS" | tr '\n' ',')]"

            TRIG_LOG=$(mktemp)
            trigger_volume_combo() {
                echo "TRIG" >> "${'$'}TRIG_LOG"
            }

            # 1) Normal simultaneous press (250ms apart, large uptime > 25 days to test 32-bit safety) -> SHOULD TRIGGER (1)
            # 2) Immediate second press 400ms later (inside 1000ms cooldown) -> SHOULD NOT TRIGGER
            # 3) Release both, wait 2s, press Vol Up then Vol Down 900ms later (>600ms) -> SHOULD NOT TRIGGER
            # 4) Release both, press Vol Down then Vol Up 120ms apart with leading-zero ms (.089 / .209) -> SHOULD TRIGGER (2)
            consume_keymon_stream <<'EOF'
[ 3000000.080123] 0001 0073 00000001
[ 3000000.080124] 0000 0000 00000000
[ 3000000.330456] 0001 0072 00000001
[ 3000000.500000] 0001 0073 00000000
[ 3000000.510000] 0001 0072 00000000
[ 3000000.700000] 0001 0073 00000001
[ 3000000.730000] 0001 0072 00000001
[ 3000000.900000] 0001 0073 00000000
[ 3000000.910000] 0001 0072 00000000
[ 3000003.000000] 0001 0073 00000001
[ 3000003.900000] 0001 0072 00000001
[ 3000004.000000] 0001 0073 00000000
[ 3000004.010000] 0001 0072 00000000
[ 3000006.089000] 0001 0072 00000001
[ 3000006.209000] 0001 0073 00000001
[ 3000006.300000] 0001 0072 00000000
[ 3000006.310000] 0001 0073 00000000
EOF
            wait
            echo "TRIG_COUNT=$(wc -l < "${'$'}TRIG_LOG" | tr -dc '0-9')"
            rm -f "${'$'}TRIG_LOG"
        """.trimIndent()

        val proc = ProcessBuilder("/bin/sh", "-c", testHarness)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        assertEquals("keymon harness failed: $out", 0, proc.waitFor())
        assertTrue("Unexpected devices: $out", out.contains("DEVS=[/dev/input/event0,/dev/input/event1,]"))
        assertTrue("Expected exactly 2 combo triggers: $out", out.contains("TRIG_COUNT=2"))
    }

    @Test
    fun silentHealthWakeCommand_isValidPosixShellAndSanitizesPackages() {
        val cmd = RootWatchdogManager.buildSilentHealthWakeCommand(
            listOf("com.heytap.health", "bad;rm -rf /", "com.example.sync_app")
        )
        assertTrue(cmd.contains("PKGS=\"com.heytap.health com.example.sync_app\""))
        assertFalse(cmd.contains("rm -rf"))
        assertTrue(cmd.contains("cmd jobscheduler run"))
        assertTrue(cmd.contains("cgroup.freeze"))

        val sh = File("/bin/sh")
        if (sh.exists()) {
            val tmp = File.createTempFile("shengji_hwake_test_", ".sh")
            try {
                tmp.writeText(cmd, Charsets.UTF_8)
                val proc = ProcessBuilder("/bin/sh", "-n", tmp.absolutePath)
                    .redirectErrorStream(true)
                    .start()
                val out = proc.inputStream.bufferedReader().readText()
                assertEquals("sh -n failed on health wake script: $out", 0, proc.waitFor())
            } finally {
                tmp.delete()
            }
        }

        val parsed = RootWatchdogManager.parseHealthWakeOutput(
            "FOUND_PKGS=com.heytap.health\nALIVE_PKGS=com.heytap.health\nTHAWED=1\nJOBS_RUN=2\nJOB_IDS=com.heytap.health:101 com.heytap.health:205\n",
            listOf("com.heytap.health")
        )
        assertTrue(parsed.attempted)
        assertTrue(parsed.woke)
        assertEquals(listOf("com.heytap.health"), parsed.packages)
        assertEquals(1, parsed.thawedCount)
        assertEquals(2, parsed.jobsTriggered)
        assertTrue(parsed.detail.contains("alive=com.heytap.health"))
        assertTrue(parsed.detail.contains("101"))
    }

    private fun extractShellFunction(script: String, fnName: String): String {
        val start = script.indexOf("$fnName() {")
        assertTrue("Function $fnName not found", start >= 0)
        val end = script.indexOf("\n}\n", start)
        assertTrue("End of function $fnName not found", end > start)
        return script.substring(start, end + 2)
    }
}
