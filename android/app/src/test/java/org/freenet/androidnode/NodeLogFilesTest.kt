package org.freenet.androidnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class NodeLogFilesTest {
    @Test
    fun classifiesFreenetMainAndErrorRollingLogs() {
        assertTrue(NodeLogFiles.isCoreMainLog("freenet.2026-12-03-21.log"))
        assertTrue(NodeLogFiles.isCoreMainLog("freenet.log"))
        assertFalse(NodeLogFiles.isCoreMainLog("freenet.error.2026-12-03-21.log"))
        assertFalse(NodeLogFiles.isCoreMainLog("node-process.log"))

        assertTrue(NodeLogFiles.isCoreErrorLog("freenet.error.2026-12-03-21.log"))
        assertTrue(NodeLogFiles.isCoreErrorLog("freenet.error.log"))
        assertFalse(NodeLogFiles.isCoreErrorLog("freenet.2026-12-03-21.log"))
        assertFalse(NodeLogFiles.isCoreErrorLog("node-process.log"))
    }

    @Test
    fun readsChronologicalCoreLogsStripsAnsiFiltersRateLimitAndMatchesQuery() {
        val dir = Files.createTempDirectory("freenet-log-test").toFile()
        try {
            val older = File(dir, "freenet.2026-12-03-20.log").apply {
                writeText(
                    "\u001B[32mINFO\u001B[0m subscribed to BvbQPohf6micoP1CBneuhNoZUBMToy6UqW4AzodyaLMW\n" +
                        "[RATE LIMIT] noisy line\n",
                )
                setLastModified(1_000L)
            }
            val newer = File(dir, "freenet.2026-12-03-21.log").apply {
                writeText(
                    "INFO anti-entropy sync started for BvbQPohf6micoP1CBneuhNoZUBMToy6UqW4AzodyaLMW\n" +
                        "INFO heartbeat ok\n",
                )
                setLastModified(2_000L)
            }
            File(dir, "freenet.error.2026-12-03-21.log").apply {
                writeText("WARN stream timeout fetching BvbQPohf6micoP1CBneuhNoZUBMToy6UqW4AzodyaLMW\n")
                setLastModified(2_500L)
            }
            File(dir, "node-process.log").writeText("wrapper line\n")

            val nodeView = NodeLogFiles.readSource(
                logDir = dir,
                source = LogSource.Node,
                filterQuery = "",
                launcherLogsProvider = { "launcher" },
                appEventsProvider = { null },
            )
            assertTrue(nodeView.startsWith("# ${newer.name}"))
            assertTrue(nodeView.contains("INFO subscribed to BvbQPohf6micoP1CBneuhNoZUBMToy6UqW4AzodyaLMW"))
            assertTrue(nodeView.contains("INFO anti-entropy sync started"))
            assertFalse(nodeView.contains("\u001B[32m"))
            assertFalse(nodeView.contains("noisy line"))
            assertTrue(
                nodeView.indexOf("subscribed to") < nodeView.indexOf("anti-entropy sync"),
            )

            val filtered = NodeLogFiles.readSource(
                logDir = dir,
                source = LogSource.Node,
                filterQuery = "bvbqpohf",
                launcherLogsProvider = { "launcher" },
                appEventsProvider = { null },
            )
            assertTrue(filtered.contains("2 matches"))
            assertFalse(filtered.contains("heartbeat ok"))

            val errorsView = NodeLogFiles.readSource(
                logDir = dir,
                source = LogSource.Errors,
                filterQuery = "",
                launcherLogsProvider = { "launcher" },
                appEventsProvider = { null },
            )
            assertTrue(errorsView.contains("WARN stream timeout"))
            assertFalse(errorsView.contains("heartbeat ok"))

            val launcherView = NodeLogFiles.readSource(
                logDir = dir,
                source = LogSource.Launcher,
                filterQuery = "",
                launcherLogsProvider = { "process started" },
                appEventsProvider = { "2026-12-03T21:00:00Z network Wi-Fi" },
            )
            assertTrue(launcherView.contains("process started"))
            assertTrue(launcherView.contains("network Wi-Fi"))

            val exportAll = NodeLogFiles.buildExportText(
                logDir = dir,
                source = LogSource.Node,
                filterQuery = "",
                launcherLogsProvider = { "process started" },
                appEventsProvider = { "event 1" },
            )
            assertTrue(exportAll.contains("=== LAUNCHER & ANDROID EVENTS ==="))
            assertTrue(exportAll.contains("=== FREENET CORE ERRORS (WARN/ERROR) ==="))
            assertTrue(exportAll.contains("=== FREENET CORE NODE LOG ==="))
            assertTrue(exportAll.contains("WARN stream timeout"))
            assertTrue(exportAll.contains("anti-entropy sync"))

            assertEquals(listOf(newer, older), NodeLogFiles.listCoreFiles(dir, errorsOnly = false))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun reportsEmptyAndNoMatchStatesClearly() {
        val dir = Files.createTempDirectory("freenet-log-empty").toFile()
        try {
            val emptyNode = NodeLogFiles.readSource(
                logDir = dir,
                source = LogSource.Node,
                filterQuery = "",
                launcherLogsProvider = { "" },
                appEventsProvider = { null },
            )
            assertTrue(emptyNode.contains("No freenet-core log files found yet"))

            val emptyErrors = NodeLogFiles.readSource(
                logDir = dir,
                source = LogSource.Errors,
                filterQuery = "",
                launcherLogsProvider = { "" },
                appEventsProvider = { null },
            )
            assertTrue(emptyErrors.contains("No freenet-core warning/error logs yet"))

            val noLauncherMatch = NodeLogFiles.readSource(
                logDir = dir,
                source = LogSource.Launcher,
                filterQuery = "missing-token",
                launcherLogsProvider = { "process started" },
                appEventsProvider = { null },
            )
            assertTrue(noLauncherMatch.contains("0 matches"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
