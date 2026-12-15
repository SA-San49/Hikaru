package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.CommentumProvider
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import eu.kanade.tachiyomi.data.comments.model.CommentumRoleState
import eu.kanade.tachiyomi.ui.comments.CommunityManagementScreenModel
import eu.kanade.tachiyomi.ui.comments.ManagementTab
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CommentumRoleAndSecurityTest {

    @Test
    fun `canModerate enforces exact Commentum v2 hierarchy and protects owner`() {
        // Nobody can moderate OWNER (including OWNER themselves)
        for (actor in CommentumRole.entries) {
            assertFalse(actor.canModerate(CommentumRole.OWNER), "$actor must not moderate OWNER")
        }
        // OWNER can moderate everyone below OWNER
        assertTrue(CommentumRole.OWNER.canModerate(CommentumRole.APP_OWNER))
        assertTrue(CommentumRole.OWNER.canModerate(CommentumRole.SUPER_ADMIN))
        assertTrue(CommentumRole.OWNER.canModerate(CommentumRole.ADMIN))
        assertTrue(CommentumRole.OWNER.canModerate(CommentumRole.MODERATOR))
        assertTrue(CommentumRole.OWNER.canModerate(CommentumRole.USER))

        // APP_OWNER and SUPER_ADMIN can moderate user/moderator/admin only
        for (actor in listOf(CommentumRole.APP_OWNER, CommentumRole.SUPER_ADMIN)) {
            assertTrue(actor.canModerate(CommentumRole.USER))
            assertTrue(actor.canModerate(CommentumRole.MODERATOR))
            assertTrue(actor.canModerate(CommentumRole.ADMIN))
            assertFalse(actor.canModerate(CommentumRole.SUPER_ADMIN))
            assertFalse(actor.canModerate(CommentumRole.APP_OWNER))
        }

        // ADMIN can moderate user/moderator only
        assertTrue(CommentumRole.ADMIN.canModerate(CommentumRole.USER))
        assertTrue(CommentumRole.ADMIN.canModerate(CommentumRole.MODERATOR))
        assertFalse(CommentumRole.ADMIN.canModerate(CommentumRole.ADMIN))

        // MODERATOR can moderate user only
        assertTrue(CommentumRole.MODERATOR.canModerate(CommentumRole.USER))
        assertFalse(CommentumRole.MODERATOR.canModerate(CommentumRole.MODERATOR))

        // USER cannot moderate anyone
        assertFalse(CommentumRole.USER.canModerate(CommentumRole.USER))
    }

    @Test
    fun `canAssignRole enforces exact assignment rules and blocks owner mutation`() {
        for (actor in CommentumRole.entries) {
            assertFalse(actor.canAssignRole(CommentumRole.OWNER, CommentumRole.USER))
            assertFalse(actor.canAssignRole(CommentumRole.USER, CommentumRole.OWNER))
        }
        assertEquals(
            listOf(CommentumRole.USER, CommentumRole.MODERATOR),
            CommentumRole.ADMIN.assignableRolesFor(CommentumRole.USER),
        )
        assertTrue(CommentumRole.ADMIN.assignableRolesFor(CommentumRole.ADMIN).isEmpty())
        assertEquals(
            listOf(CommentumRole.USER, CommentumRole.MODERATOR, CommentumRole.ADMIN),
            CommentumRole.SUPER_ADMIN.assignableRolesFor(CommentumRole.USER),
        )
        assertEquals(
            listOf(CommentumRole.USER, CommentumRole.MODERATOR, CommentumRole.ADMIN),
            CommentumRole.APP_OWNER.assignableRolesFor(CommentumRole.MODERATOR),
        )
        assertEquals(
            listOf(
                CommentumRole.USER,
                CommentumRole.MODERATOR,
                CommentumRole.ADMIN,
                CommentumRole.SUPER_ADMIN,
                CommentumRole.APP_OWNER,
            ),
            CommentumRole.OWNER.assignableRolesFor(CommentumRole.USER),
        )
        assertTrue(CommentumRole.MODERATOR.assignableRolesFor(CommentumRole.USER).isEmpty())
    }

    @Test
    fun `management tabs adapt strictly to all 6 roles`() {
        assertTrue(CommunityManagementScreenModel.computeTabsForRole(CommentumRole.USER).isEmpty())
        assertEquals(
            listOf(ManagementTab.REPORTS, ManagementTab.USERS),
            CommunityManagementScreenModel.computeTabsForRole(CommentumRole.MODERATOR),
        )
        assertEquals(
            listOf(ManagementTab.REPORTS, ManagementTab.USERS, ManagementTab.ANNOUNCEMENTS),
            CommunityManagementScreenModel.computeTabsForRole(CommentumRole.ADMIN),
        )
        assertEquals(
            listOf(ManagementTab.REPORTS, ManagementTab.USERS, ManagementTab.ANNOUNCEMENTS),
            CommunityManagementScreenModel.computeTabsForRole(CommentumRole.APP_OWNER),
        )
        assertEquals(
            listOf(
                ManagementTab.REPORTS,
                ManagementTab.USERS,
                ManagementTab.ANNOUNCEMENTS,
                ManagementTab.STAFF,
            ),
            CommunityManagementScreenModel.computeTabsForRole(CommentumRole.SUPER_ADMIN),
        )
        assertEquals(
            listOf(
                ManagementTab.REPORTS,
                ManagementTab.USERS,
                ManagementTab.ANNOUNCEMENTS,
                ManagementTab.STAFF,
            ),
            CommunityManagementScreenModel.computeTabsForRole(CommentumRole.OWNER),
        )
    }

    @Test
    fun `repository clears privileged role immediately on logout or account switch`() = runTest {
        val api = mockk<CommentumApi>()
        val authProvider = mockk<CommentumAuthProvider>()
        val repo = CommentsRepository(api, authProvider)

        val ownerSession = CommentumOAuthSession(CommentumProvider.ANILIST, "tok-owner", "owner", "al:owner:1")
        val regularSession = CommentumOAuthSession(CommentumProvider.MAL, "tok-user", "regular", "mal:regular:2")

        every { authProvider.activeSession(any()) } returns ownerSession
        coEvery { api.getRole(ownerSession) } returns CommentumIdentity(
            provider = CommentumProvider.ANILIST,
            userId = "7681631",
            username = "owner",
            role = CommentumRole.OWNER,
            sessionFingerprint = ownerSession.fingerprint,
        )
        coEvery { api.getProfile(ownerSession, any()) } answers { secondArg() }

        val first = repo.refreshRole(force = true)
        assertTrue(first is CommentumRoleState.Verified)
        assertEquals(CommentumRole.OWNER, repo.currentRole)

        // Switch to a regular MAL account — owner role MUST be replaced immediately
        every { authProvider.activeSession(any()) } returns regularSession
        coEvery { api.getRole(regularSession) } returns CommentumIdentity(
            provider = CommentumProvider.MAL,
            userId = "7681631",
            username = "regular",
            role = CommentumRole.USER,
            sessionFingerprint = regularSession.fingerprint,
        )
        coEvery { api.getProfile(regularSession, any()) } answers { secondArg() }

        repo.refreshRole(force = false)
        assertEquals(CommentumRole.USER, repo.currentRole)
        assertFalse(repo.currentIdentity?.isStaff == true)

        // Non-staff attempt to call staff action is rejected before network
        val staffAttempt = runCatching { repo.getReportsQueue() }.exceptionOrNull()
        assertTrue(staffAttempt is CommentumForbiddenException)

        // Logout clears identity completely
        every { authProvider.activeSession(any()) } returns null
        val signedOut = repo.refreshRole()
        assertEquals(CommentumRoleState.SignedOut, signedOut)
        assertNull(repo.currentIdentity)
        assertEquals(CommentumRole.USER, repo.currentRole)
    }

    @Test
    fun `403 on staff mutation triggers fresh role verification`() = runTest {
        val api = mockk<CommentumApi>()
        val authProvider = mockk<CommentumAuthProvider>()
        val repo = CommentsRepository(api, authProvider)

        val modSession = CommentumOAuthSession(CommentumProvider.ANILIST, "tok-mod", "mod", "al:mod:1")
        every { authProvider.activeSession(any()) } returns modSession
        coEvery { api.getRole(modSession) } returnsMany listOf(
            CommentumIdentity(CommentumProvider.ANILIST, "5", "mod", role = CommentumRole.MODERATOR, sessionFingerprint = modSession.fingerprint),
            CommentumIdentity(CommentumProvider.ANILIST, "5", "mod", role = CommentumRole.USER, sessionFingerprint = modSession.fingerprint),
        )
        coEvery { api.getProfile(modSession, any()) } answers { secondArg() }
        coEvery { api.banUser(modSession, any(), any(), any(), any(), any(), any(), any()) } throws
            CommentumForbiddenException("Admin role required")

        repo.refreshRole(force = true)
        assertEquals(CommentumRole.MODERATOR, repo.currentRole)

        val err = runCatching { repo.banUser("9", "anilist", "spam") }.exceptionOrNull()
        assertTrue(err is CommentumForbiddenException)
        // Demoted role should now be reflected after automatic 403 refresh
        assertEquals(CommentumRole.USER, repo.currentRole)
        coVerify(exactly = 2) { api.getRole(modSession) }
    }

    @Test
    fun `transient 401 when AniList token is valid retries and records deleted announcement`() = runTest {
        val api = mockk<CommentumApi>()
        val authProvider = mockk<CommentumAuthProvider>()
        val repo = CommentsRepository(api, authProvider)

        val ownerSession = CommentumOAuthSession(CommentumProvider.ANILIST, "tok-valid", "owner", "al:owner:1")
        every { authProvider.activeSession(any()) } returns ownerSession
        coEvery { api.getRole(ownerSession) } returns CommentumIdentity(
            provider = CommentumProvider.ANILIST,
            userId = "7681631",
            username = "owner",
            avatarUrl = "https://example.com/a.png",
            role = CommentumRole.OWNER,
            sessionFingerprint = ownerSession.fingerprint,
        )
        coEvery { api.verifyAnilistTokenDirectly("tok-valid") } returns DirectAnilistTokenStatus.VALID
        var calls = 0
        coEvery { api.deleteAnnouncement(ownerSession, 42L) } coAnswers {
            calls += 1
            if (calls == 1) {
                throw CommentumUnauthorizedException("Invalid or expired access token")
            }
            ""
        }

        repo.refreshRole(force = true)
        repo.deleteAnnouncement(42L)

        assertEquals(2, calls)
        assertEquals(CommentumRole.OWNER, repo.currentRole)
        assertTrue(42L in repo.currentDeletedAnnouncementIds())
    }

    @Test
    fun `repeated transient 401 throws CommentumTransientAuthException without clearing verified identity`() = runTest {
        val api = mockk<CommentumApi>()
        val authProvider = mockk<CommentumAuthProvider>()
        val repo = CommentsRepository(api, authProvider)

        val ownerSession = CommentumOAuthSession(CommentumProvider.ANILIST, "tok-busy", "owner", "al:owner:2")
        every { authProvider.activeSession(any()) } returns ownerSession
        coEvery { api.getRole(ownerSession) } returns CommentumIdentity(
            provider = CommentumProvider.ANILIST,
            userId = "7681631",
            username = "owner",
            avatarUrl = "https://example.com/a.png",
            role = CommentumRole.OWNER,
            sessionFingerprint = ownerSession.fingerprint,
        )
        coEvery { api.verifyAnilistTokenDirectly("tok-busy") } returns DirectAnilistTokenStatus.VALID
        coEvery { api.deleteAnnouncement(ownerSession, 99L) } throws
            CommentumUnauthorizedException("Invalid or expired access token")

        repo.refreshRole(force = true)
        val err = runCatching { repo.deleteAnnouncement(99L) }.exceptionOrNull()

        assertTrue(err is CommentumTransientAuthException)
        assertEquals(CommentumRole.OWNER, repo.currentRole)
        assertFalse(99L in repo.currentDeletedAnnouncementIds())
    }

    @Test
    fun `confirmed expired AniList token clears session and throws unauthorized`() = runTest {
        val api = mockk<CommentumApi>()
        val authProvider = mockk<CommentumAuthProvider>()
        val repo = CommentsRepository(api, authProvider)

        val ownerSession = CommentumOAuthSession(CommentumProvider.ANILIST, "tok-dead", "owner", "al:owner:3")
        every { authProvider.activeSession(any()) } returns ownerSession
        coEvery { api.getRole(ownerSession) } returns CommentumIdentity(
            provider = CommentumProvider.ANILIST,
            userId = "7681631",
            username = "owner",
            avatarUrl = "https://example.com/a.png",
            role = CommentumRole.OWNER,
            sessionFingerprint = ownerSession.fingerprint,
        )
        coEvery { api.verifyAnilistTokenDirectly("tok-dead") } returns DirectAnilistTokenStatus.EXPIRED_OR_REVOKED
        coEvery { api.deleteAnnouncement(ownerSession, 77L) } throws
            CommentumUnauthorizedException("Invalid or expired access token")

        repo.refreshRole(force = true)
        val err = runCatching { repo.deleteAnnouncement(77L) }.exceptionOrNull()

        assertTrue(err is CommentumUnauthorizedException)
        assertNull(repo.currentIdentity)
        assertEquals(CommentumRoleState.SignedOut, repo.roleState.value)
    }
}
