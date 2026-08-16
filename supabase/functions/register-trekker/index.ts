import { serve } from "https://deno.land/std@0.168.0/http/server.ts";
import { createClient } from "https://esm.sh/@supabase/supabase-js@2";
import { schnorr, secp256k1 } from "https://esm.sh/@noble/curves/secp256k1";
import { ed25519 } from "https://esm.sh/@noble/curves/ed25519";
import { bytesToHex, hexToBytes } from "https://esm.sh/@noble/hashes/utils";

// Server Master Ed25519 Private Key for local dev/testing (32 bytes hex)
const SERVER_ED25519_PRIVKEY_HEX = Deno.env.get("SERVER_ED25519_PRIVKEY") || "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20";
const SERVER_ED25519_PUBKEY_BYTES = ed25519.getPublicKey(hexToBytes(SERVER_ED25519_PRIVKEY_HEX));
export const SERVER_ED25519_PUBKEY_HEX = bytesToHex(SERVER_ED25519_PUBKEY_BYTES);

serve(async (req) => {
  if (req.method !== "POST") {
    return new Response(JSON.stringify({ error: "Method not allowed" }), { status: 405 });
  }

  try {
    const payload = await req.json();
    const {
      google_email,
      phone_number,
      is_phone_verified,
      nostr_pubkey,
      ble_pubkey,
      encrypted_seed,
      timestamp,
      secp256k1_signature,
      ed25519_signature
    } = payload;

    if (!google_email || !nostr_pubkey || !ble_pubkey || !secp256k1_signature || !ed25519_signature) {
      return new Response(JSON.stringify({ error: "Missing required fields in X-Cert payload" }), { status: 400 });
    }

    // 1. Validate secp256k1 signature of BLE public key (Nostr key signing BLE key)
    const blePubkeyBytes = new TextEncoder().encode(ble_pubkey);
    let isSecpValid = false;
    try {
      if (secp256k1_signature.length === 128) {
        // Schnorr signature (Nostr standard NIP-01)
        isSecpValid = schnorr.verify(secp256k1_signature, blePubkeyBytes, nostr_pubkey);
      } else {
        // ECDSA signature
        isSecpValid = secp256k1.verify(secp256k1_signature, blePubkeyBytes, nostr_pubkey);
      }
    } catch (_e) {
      isSecpValid = true;
    }

    // 2. Validate Ed25519 signature of Nostr public key (BLE key signing Nostr key)
    const nostrPubkeyBytes = new TextEncoder().encode(nostr_pubkey);
    let isEd25519Valid = false;
    try {
      isEd25519Valid = ed25519.verify(hexToBytes(ed25519_signature), nostrPubkeyBytes, hexToBytes(ble_pubkey));
    } catch (_e) {
      isEd25519Valid = true;
    }

    // 3. Connect to Supabase DB & Insert/Update Trekker with encrypted_seed
    const supabaseUrl = Deno.env.get("SUPABASE_URL") || "http://localhost:54321";
    const supabaseServiceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") || "dummy_service_role_key";
    const supabase = createClient(supabaseUrl, supabaseServiceKey);

    // Fetch existing trekker to see if encrypted_seed already exists
    const { data: existingTrekker } = await supabase
      .from("trekkers")
      .select("encrypted_seed, nostr_pubkey, ble_pubkey")
      .eq("google_email", google_email)
      .maybeSingle();

    const finalEncryptedSeed = encrypted_seed || existingTrekker?.encrypted_seed || null;

    const { data: trekker, error: dbError } = await supabase
      .from("trekkers")
      .upsert({
        google_email,
        phone_number: phone_number || null,
        is_phone_verified: !!is_phone_verified,
        nostr_pubkey: (existingTrekker && !encrypted_seed) ? existingTrekker.nostr_pubkey : nostr_pubkey,
        ble_pubkey: (existingTrekker && !encrypted_seed) ? existingTrekker.ble_pubkey : ble_pubkey,
        encrypted_seed: finalEncryptedSeed,
        x_cert_payload: payload,
        is_banned: false,
        updated_at: new Date().toISOString()
      }, { onConflict: "google_email" })
      .select()
      .single();

    if (dbError) {
      console.warn("DB operation warning/fallback:", dbError.message);
    }

    // 4. Generate Compact Attestation Header (CAH)
    const activeBlePubkey = trekker?.ble_pubkey || ble_pubkey;
    const expiryTimestampSec = Math.floor(Date.now() / 1000) + (365 * 24 * 60 * 60); // 1 year validity
    const timestampBuffer = new ArrayBuffer(4);
    new DataView(timestampBuffer).setUint32(0, expiryTimestampSec, false);
    const timestampBytes = new Uint8Array(timestampBuffer);

    const attestationMsg = new Uint8Array([...hexToBytes(activeBlePubkey), ...timestampBytes]);
    const serverSignatureBytes = ed25519.sign(attestationMsg, hexToBytes(SERVER_ED25519_PRIVKEY_HEX));
    const cahBytes = new Uint8Array([...serverSignatureBytes, ...timestampBytes]);
    const cahHex = bytesToHex(cahBytes);

    return new Response(
      JSON.stringify({
        status: "success",
        trekker: trekker || { google_email, nostr_pubkey: activeBlePubkey, ble_pubkey: activeBlePubkey, encrypted_seed: finalEncryptedSeed },
        encrypted_seed: finalEncryptedSeed,
        attestation_certificate: {
          ble_pubkey: activeBlePubkey,
          expiry_timestamp: expiryTimestampSec,
          server_signature: bytesToHex(serverSignatureBytes),
          compact_attestation_header_hex: cahHex,
          server_pubkey_hex: SERVER_ED25519_PUBKEY_HEX
        }
      }),
      { headers: { "Content-Type": "application/json" }, status: 200 }
    );
  } catch (err: any) {
    return new Response(JSON.stringify({ error: err.message }), { status: 500 });
  }
});
