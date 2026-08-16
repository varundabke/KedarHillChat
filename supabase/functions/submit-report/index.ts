import { serve } from "https://deno.land/std@0.168.0/http/server.ts";
import { createClient } from "https://esm.sh/@supabase/supabase-js@2";

serve(async (req) => {
  if (req.method !== "POST") {
    return new Response(JSON.stringify({ error: "Method not allowed" }), { status: 405 });
  }

  try {
    const { offender_ble_pubkey, encrypted_payload, ed25519_signature } = await req.json();

    if (!offender_ble_pubkey || !encrypted_payload || !ed25519_signature) {
      return new Response(JSON.stringify({ error: "Missing required report fields" }), { status: 400 });
    }

    const supabaseUrl = Deno.env.get("SUPABASE_URL") || "http://localhost:54321";
    const supabaseServiceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") || "dummy_service_role_key";
    const supabase = createClient(supabaseUrl, supabaseServiceKey);

    // Insert abuse report
    const { error: insertErr } = await supabase.from("abuse_reports").insert({
      offender_ble_pubkey,
      encrypted_payload,
      ed25519_signature
    });

    if (insertErr) {
      console.warn("Insert report warning:", insertErr.message);
    }

    // Count total reports against this offender BLE pubkey
    const { count } = await supabase
      .from("abuse_reports")
      .select("*", { count: "exact", head: true })
      .eq("offender_ble_pubkey", offender_ble_pubkey);

    const REPORT_THRESHOLD = 3;
    let isBanned = false;

    if (count && count >= REPORT_THRESHOLD) {
      isBanned = true;
      await supabase
        .from("trekkers")
        .update({ is_banned: true })
        .eq("ble_pubkey", offender_ble_pubkey);
    }

    // Fetch latest CRL (revoked BLE pubkeys list)
    const { data: revokedTrekkers } = await supabase
      .from("trekkers")
      .select("ble_pubkey")
      .eq("is_banned", true);

    const crlList = revokedTrekkers ? revokedTrekkers.map(t => t.ble_pubkey) : [];

    return new Response(
      JSON.stringify({
        status: "success",
        report_logged: true,
        offender_banned: isBanned,
        crl_list: crlList
      }),
      { headers: { "Content-Type": "application/json" }, status: 200 }
    );
  } catch (err: any) {
    return new Response(JSON.stringify({ error: err.message }), { status: 500 });
  }
});
