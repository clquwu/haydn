package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VaultLeaversTest {
    private val hub = "https://hub.example"
    private val day = 24L * 3_600_000
    private val now = 10 * day
    private val entries = mutableListOf<SpaceDesk.Entry>()

    private fun vault(id: String = "g", owner: String = "me", vault: String = "space/plans", admin: String = "admin") =
        SmallGroupMeta(id, "Team", owner, listOf("me", "bob"), createdAtMs = day, vault = vault, vaultAdmin = admin, shared = GroupSecrets.new(day))

    private fun bundle(vararg groups: SmallGroupMeta = arrayOf(vault())) = PersistedBetaBundle(
        smallGroups = groups.associateBy { it.groupIdHex },
        appState = HaydnAppState(
            isOnboarded = true, meAccountIdHex = "me",
            conversations = groups.map { BetaConversation(it.groupIdHex, it.groupIdHex, "Team", "", isGroup = true, isLocalCoppiceBacked = true) },
        ),
    )

    private fun did(what: String, whom: String, atMs: Long, detail: String = "") = apply { entries += SpaceDesk.Entry(atMs, "mod", what, whom, detail = detail) }
    private fun PersistedBetaBundle.look(atMs: Long = now, hub: String = this@VaultLeaversTest.hub) =
        withLeaversNoted("g", hub, SpaceDesk(log = entries.sortedByDescending { it.atMs }, names = mapOf("sam" to "Sam", "ann" to "Ann")), atMs)
    private fun PersistedBetaBundle.lines() = appState.conversations.first().messages.map { it.text }

    @Test
    fun the_maker_hears_once_of_somebody_who_was_banned_and_nobody_is_removed() {
        val before = bundle()
        assertEquals(before, before.look(), "nothing happened")
        did("ban", "sam", 2 * day, "files")
        val told = before.look()
        assertEquals(listOf<String?>("Sam was banned from this Space. If they are in this vault, remove them here."), told.lines())
        val line = told.appState.conversations.first().messages.single()
        assertTrue(line.isNotice && line.opensMembers)
        assertEquals(0, told.appState.conversations.first().unreadCount, "no alert")
        assertEquals(before.smallGroups.getValue("g").memberAccountIds, told.smallGroups.getValue("g").memberAccountIds)
        assertTrue(told.smallGroups.getValue("g").shared.plans == before.smallGroups.getValue("g").shared.plans)
        assertEquals(told, told.look(now + 2 * day), "once")
    }

    @Test
    fun a_removed_person_has_the_name_that_the_hub_wrote_down() {
        did("kick", "carl", 2 * day, "Carl")
        assertEquals(listOf<String?>("Carl was removed from this Space. If they are in this vault, remove them here."), bundle().look().lines())
        entries.clear()
        did("kick", "carl", 2 * day)
        assertTrue(bundle().look().lines().single()!!.startsWith("Somebody was removed"), "from an older hub")
    }

    @Test
    fun what_was_before_the_vault_or_was_taken_back_says_nothing() {
        did("ban", "sam", day).did("ban", "ann", 2 * day).did("unban", "ann", 3 * day).did("roles", "ann", 4 * day)
        val read = bundle().look()
        assertEquals(emptyList(), read.lines())
        did("ban", "ann", 5 * day)
        assertEquals(1, read.look().lines().size)
    }

    @Test
    fun many_bans_that_a_hub_invents_are_one_line_a_day() {
        repeat(500) { did("ban", "x$it", 2 * day + it) }
        var state = bundle().look()
        assertEquals(1, state.lines().size)
        repeat(50) { round ->
            did("ban", "sam$round", 3 * day + round)
            state = state.look(now + round)
        }
        assertEquals(listOf<String?>("Somebody, Somebody, Somebody and 197 more were banned or removed from this Space. If any of them are in this vault, remove them here."), state.lines())
        did("ban", "sam", 4 * day)
        state = state.look(now + day)
        assertEquals(2, state.lines().size)
        assertEquals("Sam was banned from this Space. If they are in this vault, remove them here.", state.lines().last())
        did("kick", "ann", 5 * day)
        assertEquals("Ann and Sam were banned or removed from this Space. If any of them are in this vault, remove them here.", state.look(now + day + 1).lines().last())
    }

    @Test
    fun each_hub_only_knows_what_was_done_there() {
        did("ban", "sam", 5 * day)
        val told = bundle().look()
        entries.clear()
        did("ban", "ann", 4 * day)
        assertEquals("Ann and Sam were banned or removed from this Space. If any of them are in this vault, remove them here.", told.look(hub = "https://backup.example").lines().single())
    }

    @Test
    fun whoever_leaves_a_space_leaves_its_vaults_but_closes_none() {
        val groups = bundle(
            vault("mine"), vault("theirs", owner = "bob"), vault("other", owner = "bob", vault = "space2/plans"),
            vault("group", owner = "bob", vault = "", admin = ""), vault("unproven", owner = "bob", admin = ""),
        )
        assertEquals(listOf("theirs"), groups.vaultsToLeave("space"))
    }

    @Test
    fun a_busy_space_is_not_asked_for_its_log_each_time() {
        fun space(revision: Long) = BetaSpace(SpaceManifestInfo("space", "Team", manifestRevision = revision))
        val looks = LeaversLooks()
        assertTrue(looks.isDue(space(1), 0))
        looks.looked(space(1), 0, done = true)
        assertFalse(looks.isDue(space(2), 60_000))
        assertTrue(looks.isDue(space(2), 300_000))
        assertFalse(looks.isDue(space(1), 300_000), "nothing changed")
        looks.looked(space(1), 0, done = false)
        assertTrue(looks.isDue(space(1), 300_000), "a hub didn't answer")
        looks.looked(space(1), 0, done = true)
        looks.lookAgain("space")
        assertTrue(looks.isDue(space(1), 1), "this phone banned somebody")
    }

    @Test
    fun an_entry_a_year_ahead_does_not_hide_a_later_ban_and_an_old_mark_heals() {
        did("ban", "future", now + 365 * day)
        did("ban", "sam", 2 * day)
        val after = bundle().look(now)
        assertEquals(listOf<String?>("Sam was banned from this Space. If they are in this vault, remove them here."), after.lines())
        assertEquals(2 * day, after.smallGroups.getValue("g").leavers.readUntilMs[hub])

        // An old mark already stored a year ahead heals and picks up the ban.
        val poisoned = bundle().let { b ->
            val meta = b.smallGroups.getValue("g")
            b.copy(smallGroups = mapOf("g" to meta.copy(leavers = VaultLeavers(readUntilMs = mapOf(hub to now + 365 * day)))))
        }
        val healed = poisoned.look(now)
        assertEquals(listOf<String?>("Sam was banned from this Space. If they are in this vault, remove them here."), healed.lines())
    }
}
