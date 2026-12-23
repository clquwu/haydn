package chat.haydn.shared

import org.json.JSONArray
import org.json.JSONObject

/**
 * Seed-Free Multi-Device & Browser Linking (`AGENTS.md §2.6`).
 *
 * Security invariants:
 * - The 24-word recovery phrase NEVER leaves the phone, NEVER enters the pairing link/QR,
 *   and NEVER touches the relay or browser.
 * - Companion devices generate their OWN local Falcon `DeviceIdentity` and submit ONLY their
 *   public `AuthorizedDevice` credential over the AES-GCM encrypted ephemeral pairing channel.
 * - The phone approves or revokes devices by publishing a new root-signed `AccountStatement`
 *   revision (`change_devices`) across all configured relays.
 */

internal fun AndroidHaydnBetaController.extractLinkedDevicesFromStatement(
    statementJson: String?,
    meDeviceIdHex: String,
    labels: Map<String, String>,
    idByPublicKey: Map<String, String>,
): List<LinkedDeviceInfo> {
    if (statementJson.isNullOrBlank()) {
        return if (meDeviceIdHex.isNotBlank()) {
            listOf(LinkedDeviceInfo(deviceIdHex = meDeviceIdHex, label = "This phone", isCurrentDevice = true))
        } else emptyList()
    }
    val obj = runCatching { JSONObject(statementJson) }.getOrNull() ?: return emptyList()
    val rev = obj.optLong("revision", 1L)
    val arr = obj.optJSONArray("devices") ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val d = arr.optJSONObject(i) ?: continue
            val pubHex = d.optString("public_key", "").lowercase()
            val devId = idByPublicKey[pubHex] ?: continue
            val isMe = devId.equals(meDeviceIdHex, ignoreCase = true)
            val label = when {
                isMe -> "This phone"
                !labels[devId].isNullOrBlank() -> labels[devId]!!
                else -> "Linked device ${devId.take(6)}"
            }
            add(
                LinkedDeviceInfo(
                    deviceIdHex = devId,
                    label = label,
                    isCurrentDevice = isMe,
                    statementRevision = rev,
                ),
            )
        }
    }
}

/** Device IDs come from the SDK. Working them out here once made this phone look like a stranger to itself. */
private fun AndroidHaydnBetaController.deviceIdsByPublicKey(accountIdHex: String, statementJson: String?): Map<String, String> =
    if (statementJson.isNullOrBlank()) emptyMap()
    else runCatching { verifyStatementJsonAndMeta(accountIdHex, statementJson, previousJson = null).idByPublicKey }
        .getOrDefault(emptyMap())

internal fun AndroidHaydnBetaController.syncLinkedDevicesState(b: PersistedBetaBundle): PersistedBetaBundle {
    val devices = extractLinkedDevicesFromStatement(
        statementJson = b.myLatestStatementJson,
        meDeviceIdHex = b.appState.meDeviceIdHex,
        labels = b.linkedDeviceLabels,
        idByPublicKey = deviceIdsByPublicKey(b.appState.meAccountIdHex, b.myLatestStatementJson),
    ).map { it.copy(notConnectedYet = b.browserLinks[it.deviceIdHex]?.used == false) }
    return if (devices == b.appState.linkedDevices) b
    else b.copy(appState = b.appState.copy(linkedDevices = devices))
}

internal suspend fun AndroidHaydnBetaController.startDeviceLinkSessionInternal(): Result<DeviceLinkSession> =
    serializedTx {
        runCatching {
            val app = bundle.appState
            require(app.isOnboarded && app.meAccountIdHex.isNotBlank()) { "Set up your account first." }
            val own = app.relayUrls.map { it.trim().trimEnd('/') }
            // Any of them, so that not everybody's browsers end up on the first server of the list.
            val relayOrigin = (own.filterNot { serverOutages.isDown(OhttpRoutingPolicy.normalizeOrigin(it)) }.ifEmpty { own }).randomOrNull()
                ?: error("Connect to a server before linking a device.")
            val sessionId = PlatformCrypto.randomBytes(16).toHexLower()
            val pairingKey = PlatformCrypto.randomBytes(32).toHexLower()
            val link = DevicePairingCrypto.buildPairingLink(
                sessionIdHex = sessionId,
                pairingKeyHex = pairingKey,
                accountIdHex = app.meAccountIdHex,
                relayOriginUrl = relayOrigin,
            )
            val session = DeviceLinkSession(
                sessionIdHex = sessionId,
                pairingKeyHex = pairingKey,
                pairingLink = link,
                originOperatorUrl = relayOrigin,
                expiresAtMs = PlatformCrypto.nowEpochMillis() + 5L * 60_000L,
                pendingRequest = null,
            )
            commitBundle(
                syncLinkedDevicesState(
                    bundle.copy(
                        appState = app.copy(
                            activeDeviceLinkSession = session,
                            lastSyncLabel = "Device link QR ready (expires in 5 minutes)",
                            lastError = null,
                        ),
                    ),
                ),
            )
            session
        }
    }

internal suspend fun AndroidHaydnBetaController.pollDeviceLinkSessionLocked(): CompanionLinkRequest? {
    val session = bundle.appState.activeDeviceLinkSession ?: return null
    val nowMs = PlatformCrypto.nowEpochMillis()
    // The browser asked within the first five minutes, and waits five minutes for the answer.
    val lastUse = session.expiresAtMs + if (session.sealedReplyHex == null) 0L else 5L * 60_000L
    if (nowMs >= lastUse) {
        endDeviceLinkSession("Device link code expired")
        return null
    }
    if (session.sealedReplyHex != null) {
        deliverPairingReplyLocked()
        return null
    }
    if (session.pendingRequest != null) return session.pendingRequest
    val ciphertext = relayClient().getPairingRequest(session.sessionIdHex, session.originOperatorUrl) ?: return null
    val decoded = DevicePairingCrypto.decryptRequest(
        pairingKeyHex = session.pairingKeyHex,
        sessionIdHex = session.sessionIdHex,
        accountIdHex = bundle.appState.meAccountIdHex,
        ciphertext = ciphertext,
    )
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                activeDeviceLinkSession = session.copy(pendingRequest = decoded),
                lastSyncLabel = "Approval needed for ${decoded.deviceLabel}",
            ),
        ),
    )
    return decoded
}

private fun AndroidHaydnBetaController.resolveRootSeedForDeviceChange(recoveryWords: List<String>?): ByteArray {
    val words = when {
        !recoveryWords.isNullOrEmpty() -> recoveryWords
        !bundle.appState.wordsSaved -> stateStore.readPendingRecoveryWords(bundle.appState.meAccountIdHex).orEmpty()
        else -> emptyList()
    }
    require(words.size == 24) {
        "Enter your 24 recovery words on this phone to authorize or remove a device (your words never leave this phone)."
    }
    require(Bip39.validate24Words(words)) { "Recovery words are not valid. Check spelling and order." }
    return Bip39.toSeed64(words)
}

internal suspend fun AndroidHaydnBetaController.approveDeviceLinkRequestInternal(
    recoveryWords: List<String>?,
): Result<LinkedDeviceInfo> = serializedTx {
    runCatching {
        val session = bundle.appState.activeDeviceLinkSession
            ?: error("No active device link session.")
        val req = session.pendingRequest ?: pollDeviceLinkSessionLocked()
            ?: error("Waiting for the browser or companion device to scan the code first.")
        check(session.sealedReplyHex == null) { "Already approved." }
        refreshOwnStatementsStrict()
        val latestStmtJson = requireNotNull(bundle.myLatestStatementJson) { "Missing own AccountStatement" }
        val latestObj = JSONObject(latestStmtJson)
        val devices = latestObj.getJSONArray("devices")
        val companionAuthObj = JSONObject(req.authorizedDeviceJson)
        val compPub = companionAuthObj.optString("public_key", "").lowercase()
        val add = DevicePairingCrypto.mustAuthorize(
            compPub, List(devices.length()) { devices.getJSONObject(it).optString("public_key", "").lowercase() },
        )
        val stmtJson = if (!add) latestStmtJson else {
            val seed = resolveRootSeedForDeviceChange(recoveryWords)
            try {
                val seedHex = seed.toHexLower()
                withAccount { acct ->
                    decodeOk(
                        acct.call(
                            JSONObject()
                                .put("op", "change_devices")
                                .put("seed", seedHex)
                                // Not `latestObj`: that one gets the new device too, and then its signature is wrong.
                                .put("previous", JSONObject(latestStmtJson))
                                .put("devices", devices.put(companionAuthObj))
                                .toString()
                                .toByteArray(Charsets.UTF_8),
                        ),
                    ).getJSONObject("statement").toString()
                }
            } finally {
                seed.fill(0)
            }
        }

        val meAcct = bundle.appState.meAccountIdHex
        val verified = verifyStatementJsonAndMeta(meAcct, stmtJson, previousJson = latestStmtJson.takeIf { add })
        // The ID the person compared on both screens must belong to the key being approved.
        require(verified.idByPublicKey[compPub] == req.deviceIdHex) { "The device ID does not match its key." }
        val relay = relayClient()
        relay.publishAccountStatement(
            accountIdHex = meAcct,
            statementJson = stmtJson,
            requireAllOperators = (relay.operatorUrls.size >= 2),
            allowOutage = true,
        )
        if (add) {
            // Saved before the SDK sees it, so being killed in between is repaired at the next start.
            commitBundle(bundle.copy(pendingOwnAccountStatements = listOf(stmtJson)))
            withAccount { acct ->
                decodeOk(
                    acct.call(
                        JSONObject()
                            .put("op", "observe")
                            .put("statement", JSONObject(stmtJson))
                            .toString()
                            .toByteArray(Charsets.UTF_8),
                    ),
                )
            }
        }

        val link = BrowserLink(
            channelKeyHex = PlatformCrypto.randomBytes(32).toHexLower(),
            tokenHex = PlatformCrypto.randomBytes(32).toHexLower(),
            relayUrl = session.originOperatorUrl,
            used = false,
        )
        val replyBytes = DevicePairingCrypto.encryptReply(
            pairingKeyHex = session.pairingKeyHex,
            sessionIdHex = session.sessionIdHex,
            accountIdHex = meAcct,
            reply = CompanionLinkReply(
                v = 1,
                status = "authorized",
                accountIdHex = meAcct,
                statementJson = stmtJson,
                channelKeyHex = link.channelKeyHex,
                channelTokenHex = link.tokenHex,
            ),
        )
        // The channel and the answer are saved together before the answer goes out, so both ends get the same key
        // whatever happens in between.
        commitBundle(
            syncLinkedDevicesState(
                bundle.copy(
                    myLatestStatementJson = stmtJson,
                    pendingOwnAccountStatements = emptyList(),
                    linkedDeviceLabels = bundle.linkedDeviceLabels + (req.deviceIdHex to req.deviceLabel),
                    browserLinks = bundle.browserLinks + (req.deviceIdHex to link),
                    appState = bundle.appState.copy(
                        activeDeviceLinkSession = session.copy(pendingRequest = req, sealedReplyHex = replyBytes.toHexLower()),
                        lastSyncLabel = "${req.deviceLabel} approved",
                        lastError = null,
                    ),
                ),
            ),
        )
        // If this fails, the next sync sends the same answer again.
        runCatching { deliverPairingReplyLocked() }
        updateChatServers(now = true)
        bundle.appState.linkedDevices.first { it.deviceIdHex == req.deviceIdHex }
    }.onFailure { if (isDebuggableBuild()) android.util.Log.w("HaydnLink", "not approved", it) }
}

/** Sends the saved answer until the server has it or no longer wants it. */
private suspend fun AndroidHaydnBetaController.deliverPairingReplyLocked() {
    val session = bundle.appState.activeDeviceLinkSession ?: return
    val arrived = relayClient().postPairingReply(
        session.sessionIdHex, requireNotNull(session.sealedReplyHex).hexToBytes(), session.originOperatorUrl,
    )
    endDeviceLinkSession(if (arrived) "Browser linked (seed kept off browser)" else "Browser approved, but it may not have the answer")
}

private suspend fun AndroidHaydnBetaController.endDeviceLinkSession(label: String) = commitBundle(
    bundle.copy(appState = bundle.appState.copy(activeDeviceLinkSession = null, lastSyncLabel = label)),
)

internal suspend fun AndroidHaydnBetaController.cancelDeviceLinkSessionInternal() = serializedTx {
    val session = bundle.appState.activeDeviceLinkSession ?: return@serializedTx
    // An approved browser stays in the list of devices, where it can be removed.
    if (session.pendingRequest != null && session.sealedReplyHex == null) {
        runCatching {
            val decline = DevicePairingCrypto.encryptReply(
                pairingKeyHex = session.pairingKeyHex,
                sessionIdHex = session.sessionIdHex,
                accountIdHex = bundle.appState.meAccountIdHex,
                reply = CompanionLinkReply(v = 1, status = "declined"),
            )
            relayClient().postPairingReply(session.sessionIdHex, decline, session.originOperatorUrl)
        }
    }
    endDeviceLinkSession("Device linking cancelled")
}

internal suspend fun AndroidHaydnBetaController.revokeLinkedDeviceInternal(
    deviceIdHex: String,
    recoveryWords: List<String>?,
): Result<Unit> = serializedTx {
    runCatching {
        val targetId = deviceIdHex.trim().lowercase()
        require(!targetId.equals(bundle.appState.meDeviceIdHex, ignoreCase = true)) {
            "You cannot revoke this phone from itself."
        }
        refreshOwnStatementsStrict()
        val latestStmtJson = requireNotNull(bundle.myLatestStatementJson) { "Missing own AccountStatement" }
        val latestObj = JSONObject(latestStmtJson)
        val existingArr = latestObj.getJSONArray("devices")
        val idByPublicKey = deviceIdsByPublicKey(bundle.appState.meAccountIdHex, latestStmtJson)
        val kept = JSONArray()
        var removed = false
        for (i in 0 until existingArr.length()) {
            val d = existingArr.getJSONObject(i)
            val pubHex = d.optString("public_key", "").lowercase()
            if (idByPublicKey[pubHex] == targetId) {
                removed = true
            } else {
                kept.put(d)
            }
        }
        require(removed) { "Device not found in authorized devices." }
        require(kept.length() >= 1) { "At least one authorized device must remain." }

        val seed = resolveRootSeedForDeviceChange(recoveryWords)
        val newStmtJson = try {
            val seedHex = seed.toHexLower()
            withAccount { acct ->
                decodeOk(
                    acct.call(
                        JSONObject()
                            .put("op", "change_devices")
                            .put("seed", seedHex)
                            .put("previous", latestObj)
                            .put("devices", kept)
                            .toString()
                            .toByteArray(Charsets.UTF_8),
                    ),
                ).getJSONObject("statement").toString()
            }
        } finally {
            seed.fill(0)
        }
        val meAcct = bundle.appState.meAccountIdHex
        verifyStatementJsonAndMeta(meAcct, newStmtJson, previousJson = latestStmtJson)
        val removedLink = bundle.browserLinks[targetId]
        val removedSession = browserSessions[targetId]
        // Stop sending it chats first, whatever happens to the requests below.
        commitBundle(bundle.copy(browserLinks = bundle.browserLinks - targetId))
        browserSessions.remove(targetId)?.stop()
        val relay = relayClient()
        // Clears the chats from its screen, if it is open or opens in the next minutes. Later it finds out from the account.
        if (removedLink != null) runCatching {
            val bye = BrowserUpdate(
                epoch = removedSession?.epoch.orEmpty(), n = (removedSession?.sent ?: 0L) + 1, type = "bye", now = PlatformCrypto.nowEpochMillis(),
            )
            relay.postCompanion("browser", removedLink.tokenHex, BrowserCompanion.sealUpdate(removedLink, bye), removedLink.relayUrl)
        }
        relay.publishAccountStatement(
            accountIdHex = meAcct,
            statementJson = newStmtJson,
            requireAllOperators = (relay.operatorUrls.size >= 2),
            allowOutage = true,
        )
        // Saved before the SDK sees it, so being killed in between is repaired at the next start.
        commitBundle(bundle.copy(pendingOwnAccountStatements = listOf(newStmtJson)))
        withAccount { acct ->
            decodeOk(
                acct.call(
                    JSONObject()
                        .put("op", "observe")
                        .put("statement", JSONObject(newStmtJson))
                        .toString()
                        .toByteArray(Charsets.UTF_8),
                ),
            )
        }
        commitBundle(
            syncLinkedDevicesState(
                bundle.copy(
                    myLatestStatementJson = newStmtJson,
                    pendingOwnAccountStatements = emptyList(),
                    linkedDeviceLabels = bundle.linkedDeviceLabels - targetId,
                    appState = bundle.appState.copy(
                        removalNotConfirmedBy = bundle.serversWithOwnRecord(),
                        lastSyncLabel = "Device removed",
                        lastError = null,
                    ),
                ),
            ),
        )
        // The next sync repeats this for any server that did not answer.
        updateChatServers(now = true)
        checkRemovalEverywhere()
        Unit
    }
}
