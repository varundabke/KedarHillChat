import { serve } from "https://deno.land/std@0.168.0/http/server.ts";
import { createClient } from "https://esm.sh/@supabase/supabase-js@2";

const corsHeaders = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Headers': 'authorization, x-client-info, apikey, content-type',
};

serve(async (req) => {
  if (req.method === 'OPTIONS') {
    return new Response('ok', { headers: corsHeaders });
  }

  try {
    const url = new URL(req.url);
    let query = url.searchParams.get("query") || "";

    if (!query && req.method === "POST") {
      const body = await req.json().catch(() => ({}));
      query = body.query || body.email || "";
    }

    if (!query) {
      return new Response(JSON.stringify({ status: "success", trekkers: [] }), {
        headers: { ...corsHeaders, "Content-Type": "application/json" },
        status: 200
      });
    }

    const supabaseUrl = Deno.env.get("SUPABASE_URL") || "http://localhost:54321";
    const supabaseServiceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") || "dummy_service_role_key";
    const supabase = createClient(supabaseUrl, supabaseServiceKey);

    const { data: trekkers, error } = await supabase
      .from("trekkers")
      .select("id, google_email, phone_number, is_phone_verified, nostr_pubkey, ble_pubkey, is_banned")
      .ilike("google_email", `%${query}%`)
      .eq("is_banned", false)
      .limit(10);

    if (error) {
      return new Response(JSON.stringify({ error: error.message }), {
        headers: { ...corsHeaders, "Content-Type": "application/json" },
        status: 400
      });
    }

    return new Response(
      JSON.stringify({
        status: "success",
        trekkers: trekkers || []
      }),
      { headers: { ...corsHeaders, "Content-Type": "application/json" }, status: 200 }
    );
  } catch (err: any) {
    return new Response(JSON.stringify({ error: err.message }), {
      headers: { ...corsHeaders, "Content-Type": "application/json" },
      status: 500
    });
  }
});
