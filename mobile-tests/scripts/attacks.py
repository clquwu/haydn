# attacks.py KIND MOBILE: changes a COPY of the app for three-attacks.test.ts, see build-app.sh. None of these apps may be given away.
#   attacker  breaks the rules, when somebody writes "#vault SPACE" or "#keys GROUP" as a message
#   fault     takes out two of the checks that stop it, so the first test has to fail
#   keyfault  takes out only the one for group keys, so the first test has to pass and the second to fail
import os
import sys

kind, mobile = sys.argv[1:]
shared = os.path.join(mobile, 'shared/src')
CONTROLLER = 'androidMain/kotlin/chat/haydn/shared/AndroidHaydnBetaController.kt'
SPACES = 'androidMain/kotlin/chat/haydn/shared/BetaControllerSpaces.kt'
BOXES = 'androidMain/kotlin/chat/haydn/shared/BetaControllerGroupBoxes.kt'
MODELS = 'commonMain/kotlin/chat/haydn/shared/HaydnSpacesModels.kt'


def change(file, old, new):
    path = os.path.join(shared, file)
    text = open(path).read()
    if text.count(old) != 1:
        sys.exit(f'{file} has changed. Look for this place and correct attacks.py: {old}')
    open(path, 'w').write(text.replace(old, new))


NOTE = '        if (conversationId == NOTES_CHAT) return addNoteLocked(clean, replyToEventIdHex)\n'
COMMANDS = NOTE + '''        if (clean.startsWith("#keys ")) return runCatching {
            val group = bundle.appState.conversations.first { it.title == clean.removePrefix("#keys ") }
            fun random() = PlatformCrypto.randomBytes(32).toHexLower()
            val keys = EventKind.GroupKeys(
                groupId = group.id, title = group.title, number = 1_000, key = random(), slot = random(), ownerKey = random(), people = 2,
                boxes = listOf(EventKind.GroupKeys.Box(bundle.appState.relayUrls.first(), random(), random())),
            )
            enqueueAndTransmitControlEvent(bundle.conversationMeta.getValue(conversationId), HaydnEvent(eventIdHex = eventId, createdAtMs = PlatformCrypto.nowEpochMillis(), kind = keys))
            Unit
        }
        if (clean.startsWith("#vault ")) {
            val space = bundle.appState.spaces.first { it.name == clean.removePrefix("#vault ") }
            val channel = space.manifest.channels.first { it.privacyTier == SpaceChannelPrivacyTier.PRIVATE_VAULT }.channelId
            controllerScope.launch { runCatching { activateSpacePrivateVaultFlow(space.id, channel, listOf(conversationId)) }.onFailure { android.util.Log.e("HaydnAttack", "no vault", it) } }
            return Result.success(Unit)
        }
'''

if kind == 'attacker':
    change(CONTROLLER, NOTE, COMMANDS)
    change(SPACES, '        require(linked != null || target.isAdmin()) { "Only an admin can activate this vault." }\n', '')
elif kind in ('fault', 'keyfault'):
    change(BOXES, '!it.ownerLostReadOnly && it.shared.isFromOneOf(sender, setOf(phone)) ||', 'true ||')
    if kind == 'fault':
        change(MODELS, 'val free = active.filter { it.id !in used && !adminByGroup[it.id].isNullOrBlank() }', 'val free = active.filter { it.id !in used }')
        change(MODELS, 'val groups = free.filter { space.isAdmin(adminByGroup.getValue(it.id).trim().lowercase()) }', 'val groups = free')
else:
    sys.exit(f'attacker, fault or keyfault, not {kind}')
