package app.hermes.companion

import app.hermes.companion.model.AgentSession
import app.hermes.companion.model.CronJob
import app.hermes.companion.model.GitStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RefreshResultsTest {
    private val boom = Result.failure<Nothing>(RuntimeException("offline"))
    private val job = CronJob("daily", "Daily summary")
    private val dirty = GitStatus(branch = "main", modifiedFiles = listOf("A.kt"))
    private val session = AgentSession("s1", "codex", status = "running")

    @Test fun aFailedScheduleRefreshKeepsTheListAndSaysSo() {
        val st = CompanionState(cronJobs = listOf(job), cronLoading = true).withCronResult(boom)
        assertEquals(listOf(job), st.cronJobs)
        assertEquals(REFRESH_FAILED_KEPT, st.cronError)
        assertEquals(false, st.cronLoading)
    }

    @Test fun aFailedFirstScheduleLoadReportsTheFailureNotAnEmptyList() {
        val st = CompanionState().withCronResult(boom)
        assertEquals("Couldn’t load schedules.", st.cronError)
        assertEquals(emptyList<CronJob>(), st.cronJobs)
    }

    @Test fun aSuccessfulScheduleRefreshReplacesTheListAndClearsTheError() {
        val st = CompanionState(cronJobs = listOf(job), cronError = REFRESH_FAILED_KEPT).withCronResult(Result.success(emptyList()))
        assertEquals(emptyList<CronJob>(), st.cronJobs)
        assertNull(st.cronError)
    }

    @Test fun aFailedGitRefreshKeepsTheStatusAndSaysSo() {
        val st = CompanionState(gitStatus = dirty, gitLoading = true).withGitResult(boom)
        assertEquals(dirty, st.gitStatus)
        assertEquals(REFRESH_FAILED_KEPT, st.gitError)
        assertEquals(false, st.gitLoading)
    }

    @Test fun aFailedFirstGitReadReportsTheFailureNotACleanTree() {
        val st = CompanionState().withGitResult(boom)
        assertNull(st.gitStatus)
        assertEquals("Couldn’t read changes from the host.", st.gitError)
    }

    @Test fun aSuccessfulGitRefreshClearsTheError() {
        val st = CompanionState(gitStatus = dirty, gitError = REFRESH_FAILED_KEPT).withGitResult(Result.success(GitStatus()))
        assertNull(st.gitError)
        assertEquals(GitStatus(), st.gitStatus)
    }

    @Test fun aFailedSessionRefreshKeepsTheRows() {
        val st = CompanionState(agentSessions = listOf(session), agentSessionsLoading = true).withAgentSessionsFailure(false, "network down")
        assertEquals(listOf(session), st.agentSessions)
        assertEquals(REFRESH_FAILED_KEPT, st.agentError)
        assertEquals(false, st.agentSessionsLoading)
    }

    @Test fun aFailedFirstSessionLoadShowsTheRealReason() {
        val st = CompanionState().withAgentSessionsFailure(false, "network down")
        assertEquals("network down", st.agentError)
    }

    @Test fun aHostWithoutThePluginReallyHasNoSessions() {
        val st = CompanionState(agentSessions = listOf(session)).withAgentSessionsFailure(true, "ignored")
        assertEquals(emptyList<AgentSession>(), st.agentSessions)
        assertEquals("host plugin has no agent sessions · update hermes-companion", st.agentError)
    }
}
