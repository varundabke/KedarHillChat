package com.bitchat.android.services

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class TrekkerUser(
    val id: String,
    val googleEmail: String,
    val phoneNumber: String?,
    val isPhoneVerified: Boolean,
    val nostrPubkey: String,
    val blePubkey: String
)

class TrekkerFriendRepository(private val context: Context) {

    companion object {
        private const val TAG = "TrekkerFriendRepository"
        var SEARCH_FUNCTION_URL = "https://ozvqieviobosviyxtobs.supabase.co/functions/v1/search-trekkers"
        var SUPABASE_ANON_KEY = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6Im96dnFpZXZpb2Jvc3ZpeXh0b2JzIiwicm9sZSI6ImFub24iLCJpYXQiOjE3ODY1OTY3MDMsImV4cCI6MjEwMjE3MjcwM30.WoobZSCd-rHYDfPJKlc6H6__pETP2pvWA5jvbO6sBtI"
    }

    suspend fun searchTrekkersByEmail(queryEmail: String): List<TrekkerUser> {
        if (queryEmail.isBlank()) return emptyList()

        return try {
            val encodedQuery = URLEncoder.encode(queryEmail.trim(), "UTF-8")
            val fullUrl = "$SEARCH_FUNCTION_URL?query=$encodedQuery"
            val url = URL(fullUrl)
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $SUPABASE_ANON_KEY")
            conn.setRequestProperty("apikey", SUPABASE_ANON_KEY)
            conn.connectTimeout = 10000
            conn.readTimeout = 10000

            val responseCode = conn.responseCode
            val stream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
            val responseText = stream?.bufferedReader()?.use { it.readText() } ?: ""

            if (responseCode !in 200..299) {
                Log.e(TAG, "Search trekkers failed HTTP $responseCode: $responseText")
                return emptyList()
            }

            val jsonObj = JSONObject(responseText)
            val trekkersArr = jsonObj.optJSONArray("trekkers") ?: return emptyList()
            val result = mutableListOf<TrekkerUser>()

            for (i in 0 until trekkersArr.length()) {
                val item = trekkersArr.getJSONObject(i)
                result.add(
                    TrekkerUser(
                        id = item.optString("id", ""),
                        googleEmail = item.optString("google_email", ""),
                        phoneNumber = if (item.isNull("phone_number")) null else item.optString("phone_number"),
                        isPhoneVerified = item.optBoolean("is_phone_verified", false),
                        nostrPubkey = item.optString("nostr_pubkey", ""),
                        blePubkey = item.optString("ble_pubkey", "")
                    )
                )
            }

            result
        } catch (e: Exception) {
            Log.e(TAG, "Error searching trekkers by email: ${e.message}")
            emptyList()
        }
    }

    suspend fun lookupTrekkerByNostrPubkey(pubkeyHex: String): TrekkerUser? {
        if (pubkeyHex.isBlank()) return null
        return try {
            val encodedQuery = URLEncoder.encode(pubkeyHex.trim(), "UTF-8")
            val fullUrl = "$SEARCH_FUNCTION_URL?nostr_pubkey=$encodedQuery"
            val url = URL(fullUrl)
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $SUPABASE_ANON_KEY")
            conn.setRequestProperty("apikey", SUPABASE_ANON_KEY)
            conn.connectTimeout = 5000
            conn.readTimeout = 5000

            val responseCode = conn.responseCode
            val stream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
            val responseText = stream?.bufferedReader()?.use { it.readText() } ?: ""

            if (responseCode !in 200..299) return null

            val jsonObj = JSONObject(responseText)
            val trekkersArr = jsonObj.optJSONArray("trekkers") ?: return null
            if (trekkersArr.length() > 0) {
                val item = trekkersArr.getJSONObject(0)
                TrekkerUser(
                    id = item.optString("id", ""),
                    googleEmail = item.optString("google_email", ""),
                    phoneNumber = if (item.isNull("phone_number")) null else item.optString("phone_number"),
                    isPhoneVerified = item.optBoolean("is_phone_verified", false),
                    nostrPubkey = item.optString("nostr_pubkey", ""),
                    blePubkey = item.optString("ble_pubkey", "")
                )
            } else null
        } catch (_: Exception) { null }
    }
}
