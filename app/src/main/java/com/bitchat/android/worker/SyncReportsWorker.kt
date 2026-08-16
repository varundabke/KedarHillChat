package com.bitchat.android.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.bitchat.android.db.ReportDatabase
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class SyncReportsWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

        companion object {
            private const val TAG = "SyncReportsWorker"
            var EDGE_FUNCTION_URL = "https://ozvqieviobosviyxtobs.supabase.co/functions/v1/submit-report"
            var SUPABASE_ANON_KEY = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6Im96dnFpZXZpb2Jvc3ZpeXh0b2JzIiwicm9sZSI6ImFub24iLCJpYXQiOjE3ODY1OTY3MDMsImV4cCI6MjEwMjE3MjcwM30.WoobZSCd-rHYDfPJKlc6H6__pETP2pvWA5jvbO6sBtI"
        }

        override suspend fun doWork(): Result {
            Log.i(TAG, "Starting periodic sync of abuse report queue...")
            val db = ReportDatabase.getInstance(applicationContext)
            val dao = db.reportDao()
            val pendingReports = dao.getPendingReports()

            if (pendingReports.isEmpty()) {
                Log.d(TAG, "No pending abuse reports to sync.")
                return Result.success()
            }

            var hasFailure = false

            for (report in pendingReports) {
                try {
                    val url = URL(EDGE_FUNCTION_URL)
                    val conn = url.openConnection() as HttpURLConnection
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("Authorization", "Bearer $SUPABASE_ANON_KEY")
                    conn.setRequestProperty("apikey", SUPABASE_ANON_KEY)
                    conn.doOutput = true

                val payload = JSONObject().apply {
                    put("offender_ble_pubkey", report.offenderBlePubkey)
                    put("encrypted_payload", report.encryptedPayload)
                    put("ed25519_signature", report.ed25519Signature)
                }.toString()

                conn.outputStream.use { os ->
                    os.write(payload.toByteArray(Charsets.UTF_8))
                }

                val responseCode = conn.responseCode
                if (responseCode in 200..299) {
                    val respText = conn.inputStream.bufferedReader().use { it.readText() }
                    val respJson = JSONObject(respText)
                    if (respJson.optString("status") == "success") {
                        dao.markAsSubmitted(report.id)
                        Log.i(TAG, "Successfully submitted report ID ${report.id} for offender ${report.offenderBlePubkey}")
                    } else {
                        hasFailure = true
                    }
                } else {
                    hasFailure = true
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error submitting report ID ${report.id}: ${e.message}")
                hasFailure = true
            }
        }

        return if (hasFailure) Result.retry() else Result.success()
    }
}
