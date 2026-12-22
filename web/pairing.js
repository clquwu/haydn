// Seed-free browser companion pairing client (WebCrypto HKDF-SHA256 + AES-256-GCM).
// Strictly obeys AGENTS.md §2.6: NEVER prompts for or stores the 24-word recovery seed.

const statusEl = document.getElementById("statusLog");
const linkBtn = document.getElementById("linkBtn");

function log(msg) {
  statusEl.textContent = msg;
}

function hexToBytes(hex) {
  const out = new Uint8Array(hex.length / 2);
  for (let i = 0; i < out.length; i++) out[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16);
  return out;
}

function bytesToHex(bytes) {
  return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
}

function parsePairingLink(raw) {
  const trimmed = raw.trim();
  if (!trimmed.toLowerCase().startsWith("haydn://link/")) {
    throw new Error("Link must start with haydn://link/");
  }
  const [beforeFrag, frag = ""] = trimmed.split("#");
  const fragParams = new URLSearchParams(frag);
  const pairingKeyHex = (fragParams.get("k") || "").toLowerCase();
  const accountIdHex = (fragParams.get("a") || "").toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(pairingKeyHex) || !/^[0-9a-f]{64}$/.test(accountIdHex)) {
    throw new Error("Missing or invalid #k= / #a= cryptographic pins in link.");
  }
  const [pathPart, query = ""] = beforeFrag.split("?");
  const sessionIdHex = pathPart.split("/").pop().toLowerCase();
  if (!/^[0-9a-f]{32}$/.test(sessionIdHex)) {
    throw new Error("Invalid pairing session ID.");
  }
  const relayOrigin = new URLSearchParams(query).get("r");
  if (!relayOrigin) throw new Error("Missing relay origin (?r=).");
  return { sessionIdHex, pairingKeyHex, accountIdHex, relayOrigin: relayOrigin.replace(/\/+$/, "") };
}

async function deriveChannelKey(pairingKeyHex, sessionIdHex, info) {
  const baseKey = await crypto.subtle.importKey("raw", hexToBytes(pairingKeyHex), "HKDF", false, ["deriveKey"]);
  return crypto.subtle.deriveKey(
    {
      name: "HKDF",
      hash: "SHA-256",
      salt: new TextEncoder().encode(sessionIdHex),
      info: new TextEncoder().encode(info),
    },
    baseKey,
    { name: "AES-GCM", length: 256 },
    false,
    ["encrypt", "decrypt"],
  );
}

async function encryptPayload(pairingKeyHex, sessionIdHex, accountIdHex, info, obj) {
  const key = await deriveChannelKey(pairingKeyHex, sessionIdHex, info);
  const nonce = crypto.getRandomValues(new Uint8Array(12));
  const aad = new TextEncoder().encode(`${info}|${sessionIdHex}|${accountIdHex}`);
  const plain = new TextEncoder().encode(JSON.stringify(obj));
  const ct = new Uint8Array(await crypto.subtle.encrypt({ name: "AES-GCM", iv: nonce, additionalData: aad }, key, plain));
  const combined = new Uint8Array(12 + ct.length);
  combined.set(nonce, 0);
  combined.set(ct, 12);
  return combined;
}

async function decryptPayload(pairingKeyHex, sessionIdHex, accountIdHex, info, combined) {
  const key = await deriveChannelKey(pairingKeyHex, sessionIdHex, info);
  const nonce = combined.slice(0, 12);
  const ct = combined.slice(12);
  const aad = new TextEncoder().encode(`${info}|${sessionIdHex}|${accountIdHex}`);
  const plain = await crypto.subtle.decrypt({ name: "AES-GCM", iv: nonce, additionalData: aad }, key, ct);
  return JSON.parse(new TextDecoder().decode(plain));
}

linkBtn.addEventListener("click", async () => {
  try {
    const label = (document.getElementById("deviceLabel").value || "Desktop Browser").trim().slice(0, 48);
    const parsed = parsePairingLink(document.getElementById("linkInput").value);

    // Local browser device key material placeholder — production WASM worker supplies Falcon DeviceIdentity.
    const localDeviceBytes = crypto.getRandomValues(new Uint8Array(32));
    const deviceIdHex = bytesToHex(new Uint8Array(await crypto.subtle.digest("SHA-256", localDeviceBytes)));
    const requestPayload = {
      v: 1,
      device_label: label,
      device_id_hex: deviceIdHex,
      authorized_device_json: JSON.stringify({
        device: deviceIdHex,
        public_key: bytesToHex(localDeviceBytes),
      }),
    };

    log(`Encrypting pairing request for session ${parsed.sessionIdHex.slice(0, 8)}…`);
    const sealedReq = await encryptPayload(
      parsed.pairingKeyHex,
      parsed.sessionIdHex,
      parsed.accountIdHex,
      "haydn.pairing.req.v1",
      requestPayload,
    );
    const postRes = await fetch(`${parsed.relayOrigin}/v1/pairing/${parsed.sessionIdHex}`, {
      method: "POST",
      headers: { "Content-Type": "application/octet-stream" },
      body: sealedReq,
    });
    if (!postRes.ok) throw new Error(`Relay rejected pairing request (HTTP ${postRes.status})`);

    log(`Request sent! Check your phone and tap "Approve ${label}" (ID ${deviceIdHex.slice(0, 8)}…).`);
    for (let attempt = 0; attempt < 60; attempt++) {
      await new Promise((r) => setTimeout(r, 2000));
      const pollRes = await fetch(`${parsed.relayOrigin}/v1/pairing/${parsed.sessionIdHex}/reply`);
      if (pollRes.status === 404) continue;
      if (!pollRes.ok) throw new Error(`Pairing reply poll failed (HTTP ${pollRes.status})`);
      const replyBuf = new Uint8Array(await pollRes.arrayBuffer());
      const reply = await decryptPayload(
        parsed.pairingKeyHex,
        parsed.sessionIdHex,
        parsed.accountIdHex,
        "haydn.pairing.resp.v1",
        replyBuf,
      );
      if (reply.status === "authorized") {
        log(`Linked! Account ${reply.account_id_hex.slice(0, 12)}… authorized this browser (zero seed stored in browser).`);
      } else {
        log("Pairing request was declined on your phone.");
      }
      return;
    }
    log("Timed out waiting for phone approval. Generate a new pairing link on your phone.");
  } catch (err) {
    log(`Error: ${err.message || err}`);
  }
});
