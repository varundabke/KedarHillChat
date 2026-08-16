package com.bitchat.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bitchat.android.identity.IdentityManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RegistrationScreen(
    onRegistrationSuccess: (cahHex: String) -> Unit,
    edgeFunctionUrl: String = "https://ozvqieviobosviyxtobs.supabase.co/functions/v1/register-trekker",
    webClientId: String = "638496394535-g52uf5qav2ff05vu01v7srsvoqurps50.apps.googleusercontent.com",
    supabaseAnonKey: String = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6Im96dnFpZXZpb2Jvc3ZpeXh0b2JzIiwicm9sZSI6ImFub24iLCJpYXQiOjE3ODY1OTY3MDMsImV4cCI6MjEwMjE3MjcwM30.WoobZSCd-rHYDfPJKlc6H6__pETP2pvWA5jvbO6sBtI"
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val identityManager = remember { IdentityManager(context) }

    var selectedEmail by remember { mutableStateOf<String?>(null) }
    var phoneNumber by remember { mutableStateOf("") }
    var isPhoneVerified by remember { mutableStateOf(false) }
    var isLoading by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("") }
    var generatedMnemonic by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0F172A))
            .padding(24.dp)
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "Trekker Identity Registration",
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Hybrid Mesh & Nostr Traceability Setup",
            fontSize = 14.sp,
            color = Color(0xFF94A3B8)
        )

        Spacer(modifier = Modifier.height(32.dp))

        // Prominent Google OAuth Button
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .clickable(enabled = !isLoading) {
                    isLoading = true
                    statusText = "Opening Google Account selector..."
                    scope.launch {
                        val emailFromGoogle = performGoogleSignIn(context, webClientId)
                        if (!emailFromGoogle.isNullOrBlank()) {
                            selectedEmail = emailFromGoogle
                            statusText = "Authenticated as $emailFromGoogle"
                        } else {
                            statusText = "Google Sign-In canceled or failed"
                        }
                        isLoading = false
                    }
                },
            shape = RoundedCornerShape(27.dp),
            color = Color.White,
            shadowElevation = 4.dp
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier.padding(horizontal = 16.dp)
            ) {
                Text(
                    text = "G",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Black,
                    color = Color(0xFF4285F4)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = if (selectedEmail == null) "Sign in with Google" else "Signed in: $selectedEmail",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF1F2937)
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        OutlinedTextField(
            value = phoneNumber,
            onValueChange = { phoneNumber = it },
            label = { Text("Phone Number (Optional)", color = Color(0xFF94A3B8)) },
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Color(0xFF38BDF8),
                unfocusedBorderColor = Color(0xFF334155),
                focusedLabelColor = Color(0xFF38BDF8)
            ),
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Checkbox(
                checked = isPhoneVerified,
                onCheckedChange = { isPhoneVerified = it },
                colors = CheckboxDefaults.colors(checkedColor = Color(0xFF38BDF8))
            )
            Text(
                text = "Phone OTP Verified",
                color = Color.White,
                fontSize = 14.sp
            )
        }

        Spacer(modifier = Modifier.height(28.dp))

        Button(
            onClick = {
                val emailToUse = selectedEmail
                if (emailToUse.isNullOrBlank()) {
                    statusText = "Please tap 'Sign in with Google' above first"
                    return@Button
                }

                isLoading = true
                statusText = "Generating dual keypairs (BIP-39 secp256k1 + Ed25519)..."

                scope.launch(Dispatchers.IO) {
                    try {
                        val localSavedSeed = identityManager.getSavedSeedMnemonic()
                        var mnemonic = localSavedSeed ?: identityManager.generateMnemonic()
                        val encryptedSeedPayload = identityManager.encryptSeed(mnemonic, emailToUse)
                        generatedMnemonic = mnemonic
                        identityManager.saveSeedMnemonic(mnemonic)
                        identityManager.saveGoogleEmail(emailToUse)

                        var keys = identityManager.deriveTrekkerKeys(mnemonic)
                        var xCert = identityManager.constructXCert(
                            googleEmail = emailToUse,
                            phoneNumber = phoneNumber.ifBlank { null },
                            isPhoneVerified = isPhoneVerified,
                            keys = keys
                        )

                        withContext(Dispatchers.Main) {
                            statusText = "Submitting X-Cert Attestation & Encrypted Vault to Supabase..."
                        }

                        val url = URL(edgeFunctionUrl)
                        val conn = url.openConnection() as HttpURLConnection
                        conn.requestMethod = "POST"
                        conn.setRequestProperty("Content-Type", "application/json")
                        if (supabaseAnonKey.isNotBlank()) {
                            conn.setRequestProperty("Authorization", "Bearer $supabaseAnonKey")
                            conn.setRequestProperty("apikey", supabaseAnonKey)
                        }
                        conn.doOutput = true

                        val bodyJson = JSONObject().apply {
                            put("google_email", xCert.googleEmail)
                            put("phone_number", xCert.phoneNumber ?: JSONObject.NULL)
                            put("is_phone_verified", xCert.isPhoneVerified)
                            put("nostr_pubkey", xCert.nostrPubkey)
                            put("ble_pubkey", xCert.blePubkey)
                            put("encrypted_seed", encryptedSeedPayload)
                            put("timestamp", xCert.timestamp)
                            put("secp256k1_signature", xCert.secp256k1Signature)
                            put("ed25519_signature", xCert.ed25519Signature)
                        }.toString()

                        conn.outputStream.use { os ->
                            os.write(bodyJson.toByteArray(Charsets.UTF_8))
                        }

                        val responseCode = conn.responseCode
                        val respStream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
                        val respText = respStream?.bufferedReader()?.use { it.readText() } ?: ""

                        if (responseCode in 200..299) {
                            val respJson = JSONObject(respText)
                            if (respJson.optString("status") == "success") {
                                val returnedEncryptedSeed = respJson.optString("encrypted_seed", "")
                                if (returnedEncryptedSeed.isNotEmpty()) {
                                    val decryptedSeed = identityManager.decryptSeed(returnedEncryptedSeed, emailToUse)
                                    if (!decryptedSeed.isNullOrBlank()) {
                                        mnemonic = decryptedSeed
                                        generatedMnemonic = decryptedSeed
                                        identityManager.saveSeedMnemonic(decryptedSeed)
                                        keys = identityManager.deriveTrekkerKeys(decryptedSeed)
                                    }
                                }

                                val attestationObj = respJson.getJSONObject("attestation_certificate")
                                val cahHex = attestationObj.getString("compact_attestation_header_hex")

                                identityManager.saveAttestationCertificate(
                                    cahHex = cahHex,
                                    blePubkeyHex = keys.blePubKeyHex,
                                    nostrPubkeyHex = keys.nostrPubKeyHex,
                                    nostrPrivKeyHex = keys.nostrPrivKeyHex
                                )

                                withContext(Dispatchers.Main) {
                                    isLoading = false
                                    statusText = "Attestation & Seed Vault Sync Granted! Certificate Persisted."
                                    onRegistrationSuccess(cahHex)
                                }
                            } else {
                                val errMsg = respJson.optString("error", respText)
                                withContext(Dispatchers.Main) {
                                    isLoading = false
                                    statusText = "Registration Error: $errMsg"
                                }
                            }
                        } else {
                            withContext(Dispatchers.Main) {
                                isLoading = false
                                statusText = "HTTP $responseCode Error: $respText"
                            }
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            isLoading = false
                            statusText = "Error: ${e.localizedMessage}"
                        }
                    }
                }
            },
            enabled = !isLoading,
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7)),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth().height(50.dp)
        ) {
            if (isLoading) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), color = Color.White)
            } else {
                Text("Complete Registration & Derive Keys", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        }

        if (statusText.isNotEmpty()) {
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = statusText,
                color = if (statusText.startsWith("Attestation") || statusText.startsWith("Authenticated")) Color(0xFF4ADE80) else Color(0xFFF87171),
                fontSize = 13.sp
            )
        }

        generatedMnemonic?.let { mnem ->
            Spacer(modifier = Modifier.height(16.dp))
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("Generated BIP-39 Seed Entropy:", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                    Text(mnem, color = Color.White, fontSize = 12.sp)
                }
            }
        }
    }
}

private suspend fun performGoogleSignIn(
    context: android.content.Context,
    webClientId: String
): String? {
    val credentialManager = androidx.credentials.CredentialManager.create(context)
    val googleIdOption = com.google.android.libraries.identity.googleid.GetGoogleIdOption.Builder()
        .setFilterByAuthorizedAccounts(false)
        .setServerClientId(webClientId)
        .setAutoSelectEnabled(false)
        .build()

    val request = androidx.credentials.GetCredentialRequest.Builder()
        .addCredentialOption(googleIdOption)
        .build()

    return try {
        val activity = context as? android.app.Activity ?: return null
        val result = credentialManager.getCredential(activity, request)
        val credential = result.credential
        if (credential is androidx.credentials.CustomCredential &&
            credential.type == com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
        ) {
            val googleIdTokenCredential = com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.createFrom(credential.data)
            googleIdTokenCredential.id
        } else {
            null
        }
    } catch (e: Exception) {
        android.util.Log.w("RegistrationScreen", "Google Sign-In Credential Manager fallback: ${e.message}")
        null
    }
}
