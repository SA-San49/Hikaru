package eu.kanade.tachiyomi.data.comments.model

import androidx.compose.runtime.Immutable

private const val RANK_USER = 0
private const val RANK_MODERATOR = 1
private const val RANK_ADMIN = 2
private const val RANK_SUPER_ADMIN = 3
private const val RANK_APP_OWNER = 4
private const val RANK_OWNER = 5

@Immutable
enum class CommentumRole(
    val apiValue: String,
    val rank: Int,
    val displayLabel: String,
    val badgeLabel: String?,
) {
    USER("user", RANK_USER, "User", null),
    MODERATOR("moderator", RANK_MODERATOR, "Moderator", "MOD"),
    ADMIN("admin", RANK_ADMIN, "Admin", "ADMIN"),
    SUPER_ADMIN("super_admin", RANK_SUPER_ADMIN, "Super Admin", "SUPER ADMIN"),
    APP_OWNER("app_owner", RANK_APP_OWNER, "App Owner", "APP OWNER"),
    OWNER("owner", RANK_OWNER, "Owner", "OWNER"),
    ;

    val isStaff: Boolean
        get() = rank >= MODERATOR.rank

    val canBanUsers: Boolean
        get() = rank >= ADMIN.rank

    val canChangeRoles: Boolean
        get() = rank >= ADMIN.rank

    val canCreateAnnouncements: Boolean
        get() = rank >= MODERATOR.rank

    val canPublishOrDeleteAnnouncements: Boolean
        get() = rank >= ADMIN.rank

    val canAccessAnnouncementsPanel: Boolean
        get() = rank >= ADMIN.rank

    /**
     * Matches Commentum v2 backend announcements/router.ts:
     * handleListStaff, handleCreateStaff, and handleUpdateStaff allow only owner and super_admin.
     */
    val canAccessStaffPanel: Boolean
        get() = this == SUPER_ADMIN || this == OWNER

    /**
     * Matches Commentum v2 backend announcements/router.ts:
     * handleDeleteStaff allows only owner.
     */
    val canDeleteStaff: Boolean
        get() = this == OWNER

    val managementPanelTitle: String
        get() = when (this) {
            OWNER -> "Owner Management"
            APP_OWNER -> "App Owner Management"
            SUPER_ADMIN -> "Super Admin Panel"
            ADMIN -> "Admin Panel"
            MODERATOR -> "Moderator Panel"
            USER -> "Community"
        }

    /**
     * Exact parity with Commentum v2 shared/auth.ts canModerate(actorRole, targetRole).
     * Protected owner accounts cannot be moderated by anyone.
     */
    fun canModerate(target: CommentumRole): Boolean {
        if (target == OWNER) return false
        return when (this) {
            OWNER -> true
            APP_OWNER, SUPER_ADMIN -> target.rank <= ADMIN.rank
            ADMIN -> target.rank <= MODERATOR.rank
            MODERATOR -> target == USER
            USER -> false
        }
    }

    /**
     * Exact parity with Commentum v2 shared/auth.ts canAssignRole(actorRole, currentTargetRole, nextRole).
     * Owner cannot be assigned or modified via /users change_role.
     */
    fun canAssignRole(currentTarget: CommentumRole, nextRole: CommentumRole): Boolean {
        if (currentTarget == OWNER || nextRole == OWNER) return false
        return when (this) {
            OWNER -> true
            APP_OWNER, SUPER_ADMIN -> currentTarget.rank <= ADMIN.rank && nextRole.rank <= ADMIN.rank
            ADMIN -> currentTarget.rank <= MODERATOR.rank && nextRole.rank <= MODERATOR.rank
            MODERATOR, USER -> false
        }
    }

    fun assignableRolesFor(currentTarget: CommentumRole): List<CommentumRole> {
        return entries.filter { candidate -> canAssignRole(currentTarget, candidate) }
    }

    /**
     * Staff roles assignable via POST /announcements/staff.
     * Matches announcements/router.ts handleCreateStaff:
     * only owner can assign owner, app_owner, or super_admin.
     */
    fun assignableDashboardStaffRoles(): List<CommentumRole> = when (this) {
        OWNER -> listOf(MODERATOR, ADMIN, SUPER_ADMIN, APP_OWNER, OWNER)
        SUPER_ADMIN -> listOf(MODERATOR, ADMIN)
        else -> emptyList()
    }

    companion object {
        fun fromApi(raw: String?): CommentumRole {
            val normalized = raw?.trim()?.lowercase()?.replace(' ', '_')
            return when (normalized) {
                "owner", "global_owner", "master_owner" -> OWNER
                "app_owner", "appowner" -> APP_OWNER
                "super_admin", "superadmin" -> SUPER_ADMIN
                "admin", "administrator" -> ADMIN
                "moderator", "mod" -> MODERATOR
                else -> USER
            }
        }
    }
}

@Immutable
enum class CommentumProvider(
    val apiValue: String,
    val displayName: String,
) {
    ANILIST("anilist", "AniList"),
    MAL("mal", "MyAnimeList"),
    SIMKL("simkl", "Simkl"),
    ;

    companion object {
        fun fromApi(raw: String?): CommentumProvider? {
            return when (raw?.trim()?.lowercase()) {
                "anilist", "al" -> ANILIST
                "mal", "myanimelist" -> MAL
                "simkl" -> SIMKL
                else -> null
            }
        }
    }
}

@Immutable
data class CommentumIdentity(
    val provider: CommentumProvider,
    val userId: String,
    val username: String,
    val avatarUrl: String? = null,
    val role: CommentumRole = CommentumRole.USER,
    val isBanned: Boolean = false,
    val isMuted: Boolean = false,
    val isShadowBanned: Boolean = false,
    val warnings: Int = 0,
    val sessionFingerprint: String = "",
) {
    val qualifiedId: String
        get() = "${provider.apiValue}:$userId"

    val isStaff: Boolean
        get() = role.isStaff
}

@Immutable
sealed interface CommentumRoleState {
    data object Idle : CommentumRoleState
    data object Loading : CommentumRoleState
    data object SignedOut : CommentumRoleState
    data class Verified(val identity: CommentumIdentity) : CommentumRoleState
    data class Error(val message: String, val isUnauthorized: Boolean = false) : CommentumRoleState
}
