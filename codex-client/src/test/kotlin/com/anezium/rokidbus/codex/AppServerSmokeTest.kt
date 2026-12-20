package com.anezium.rokidbus.codex

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppServerSmokeTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun realAppServerRecoversTheExactTurnFromAnOfflineProvider() {
        val executable = System.getenv("NEXUS_CODEX_TEST_EXE")
        assumeNotNull(executable)
        val home = folder.newFolder("codex")
        val project = folder.newFolder("project")
        val log = folder.newFile("stderr")
        runBlocking {
            withTimeout(60_000) {
                OfflineTurn.verifyTurn(home, project, {}) {
                    val builder = ProcessBuilder(executable, "app-server", "--listen", "stdio://")
                        .directory(project).redirectError(ProcessBuilder.Redirect.appendTo(log))
                    builder.environment().apply {
                        keys.retainAll(setOf("SystemRoot", "SYSTEMROOT", "PATH", "Path", "TEMP", "TMP", "WINDIR"))
                        put("CODEX_HOME", home.absolutePath)
                        put("HOME", home.absolutePath)
                        put("USERPROFILE", home.absolutePath)
                    }
                    builder.start()
                }
            }
        }
    }
}
