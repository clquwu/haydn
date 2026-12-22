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
            val devId = d.optString("device", "").lowercase().ifEmpty {
                if (pubHex.isNotEmpty()) PlatformCrypto.sha256(pubHex.hexToBytes()).toHexLower() else ""
            }
            if (devId.isEmpty()) continue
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

internal fun AndroidHaydnBetaController.syncLinkedDevicesState(b: PersistedBetaBundle): PersistedBetaBundle {
    val devices = extractLinkedDevicesFromStatement(
        statementJson = b.myLatestStatementJson,
        meDeviceIdHex = b.appState.meDeviceIdHex,
        labels = b.linkedDeviceLabels,
    )
    return if (devices == b.appState.linkedDevices) b
    else b.copy(appState = b.appState.copy(linkedDevices = devices))
}

internal suspend fun AndroidHaydnBetaController.startDeviceLinkSessionInternal(): Result<DeviceLinkSession> =
    serializedTx {
        runCatching {
            val app = bundle.appState
            require(app.isOnboarded && app.meAccountIdHex.isNotBlank()) { "Set up your account first." }
            val relayOrigin = app.relayUrls.firstOrNull()?.trim()?.trimEnd('/')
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
    if (nowMs >= session.expiresAtMs) {
        commitBundle(
            bundle.copy(
                appState = bundle.appState.copy(
                    activeDeviceLinkSession = null,
                    lastSyncLabel = "Device link code expired",
                ),
            ),
        )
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
        refreshOwnStatementsStrict()
        val latestStmtJson = requireNotNull(bundle.myLatestStatementJson) { "Missing own AccountStatement" }
        val latestObj = JSONObject(latestStmtJson)
        val existingDevicesArr = latestObj.getJSONArray("devices")
        val companionAuthObj = JSONObject(req.authorizedDeviceJson)
        require(existingDevicesArr.length() < 15) { "Maximum of 15 linked devices reached." }

        val mergedDevices = JSONArray()
        var alreadyPresent = false
        val compPub = companionAuthObj.optString("public_key", "").lowercase()
        for (i in 0 until existingDevicesArr.length()) {
            val d = existingDevicesArr.getJSONObject(i)
            if (compPub.isNotEmpty() && d.optString("public_key", "").lowercase() == compPub) {
                alreadyPresent = true
            }
            mergedDevices.put(d)
        }
        if (!alreadyPresent) {
            mergedDevices.put(companionAuthObj)
        }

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
                            .put("devices", mergedDevices)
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
        val relay = relayClient()
        relay.publishAccountStatement(
            accountIdHex = meAcct,
            statementJson = newStmtJson,
            requireAllOperators = (relay.operatorUrls.size >= 2),
        )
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

        val replyBytes = DevicePairingCrypto.encryptReply(
            pairingKeyHex = session.pairingKeyHex,
            sessionIdHex = session.sessionIdHex,
            accountIdHex = meAcct,
            reply = CompanionLinkReply(
                v = 1,
                status = "authorized",
                accountIdHex = meAcct,
                statementJson = newStmtJson,
            ),
        )
        runCatching {
            relay.postPairingReply(session.sessionIdHex, replyBytes, session.originOperatorUrl)
        }

        val nextLabels = bundle.linkedDeviceLabels + (req.deviceIdHex to req.deviceLabel)
        val updatedBundle = syncLinkedDevicesState(
            bundle.copy(
                myLatestStatementJson = newStmtJson,
                linkedDeviceLabels = nextLabels,
                appState = bundle.appState.copy(
                    activeDeviceLinkSession = null,
                    lastSyncLabel = "${req.deviceLabel} linked (seed kept off browser)",
                    lastError = null,
                ),
            ),
        )
        commitBundle(updatedBundle)
        updatedBundle.appState.linkedDevices.firstOrNull { it.deviceIdHex == req.deviceIdHex }
            ?: LinkedDeviceInfo(
                deviceIdHex = req.deviceIdHex,
                label = req.deviceLabel,
                isCurrentDevice = false,
                statementRevision = JSONObject(newStmtJson).optLong("revision", 1L),
            )
    }
}

internal suspend fun AndroidHaydnBetaController.cancelDeviceLinkSessionInternal() = serializedTx {
    val session = bundle.appState.activeDeviceLinkSession ?: return@serializedTx
    if (session.pendingRequest != null) {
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
    commitBundle(
        bundle.copy(
            appState = bundle.appState.copy(
                activeDeviceLinkSession = null,
                lastSyncLabel = "Device linking cancelled",
            ),
        ),
    )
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
        val kept = JSONArray()
        var removed = false
        for (i in 0 until existingArr.length()) {
            val d = existingArr.getJSONObject(i)
            val pubHex = d.optString("public_key", "").lowercase()
            val dId = d.optString("device", "").lowercase().ifEmpty {
                if (pubHex.isNotEmpty()) PlatformCrypto.sha256(pubHex.hexToBytes()).toHexLower() else ""
            }
            if (dId == targetId) {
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
        val relay = relayClient()
        relay.publishAccountStatement(
            accountIdHex = meAcct,
            statementJson = newStmtJson,
            requireAllOperators = (relay.operatorUrls.size >= 2),
        )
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
                    linkedDeviceLabels = bundle.linkedDeviceLabels - targetId,
                    appState = bundle.appState.copy(
                        lastSyncLabel = "Device removed and revoked across servers",
                        lastError = null,
                    ),
                ),
            ),
        )
        Unit
    }
}
