@file:Suppress("SpellCheckingInspection")

package com.example.scamguard

data class ThreatAnalysisResult(
    val score: Int,
    val riskLevel: RiskLevel,
    val detectedCategory: String,
    val matchedIndicators: List<String>,
    val originalTranscript: String,
    val englishTranscript: String,
    val languageCode: String
)

object ScamThreatAnalyzer {

    // High-risk authority & coercion keywords (English + Manglish + Hinglish + Malayalam script)
    private val authorityImpersonationTerms = mapOf(
        "cbi" to 35,
        "central bureau" to 35,
        "narcotics" to 40,
        "ncb" to 35,
        "cyber crime" to 35,
        "cyber cell" to 35,
        "digital arrest" to 55,
        "arrest warrant" to 50,
        "supreme court" to 35,
        "enforcement directorate" to 40,
        "money laundering" to 45,
        "fir registered" to 40,
        "police station" to 25,
        "customs officer" to 35,
        "അറസ്റ്റ്" to 45,          // Malayalam: Arrest
        "പോലീസ്" to 30,           // Malayalam: Police
        "വാറണ്ട്" to 45,           // Malayalam: Warrant
        "अरैस्ट" to 45,            // Hindi: Arrest
        "गिरफ्तार" to 45,          // Hindi: Arrested
        "पुलिस" to 25             // Hindi: Police
    )

    private val financialBankingTerms = mapOf(
        "share otp" to 55,
        "tell me the otp" to 55,
        "six digit" to 35,
        "6 digit" to 35,
        "otp" to 35,
        "cvv" to 45,
        "atm pin" to 50,
        "upi pin" to 50,
        "kyc update" to 40,
        "kyc expired" to 45,
        "account blocked" to 40,
        "account freeze" to 45,
        "bank account" to 20,
        "pan card" to 25,
        "transfer money" to 35,
        "refundable deposit" to 45,
        "ഒടിപി" to 45,            // Malayalam: OTP
        "ബാങ്ക് അക്കൗണ്ട്" to 30,  // Malayalam: Bank Account
        "ബ്ലോക്ക്" to 30,          // Malayalam: Block
        "ओटीपी" to 45,            // Hindi: OTP
        "खाता बंद" to 40           // Hindi: Account closed/blocked
    )

    private val courierAndUtilityTerms = mapOf(
        "fedex" to 30,
        "dhl parcel" to 35,
        "illegal parcel" to 50,
        "drugs in parcel" to 55,
        "customs clearance" to 35,
        "kseb" to 30,
        "electricity bill" to 30,
        "power disconnect" to 45,
        "tonight electricity" to 40,
        "anydesk" to 55,
        "teamviewer" to 55,
        "apk file" to 40
    )

    private val urgencyCoercionModifiers = mapOf(
        "immediately" to 15,
        "right now" to 15,
        "do not disconnect" to 25,
        "stay on video" to 30,
        "don't tell anyone" to 25,
        "within two hours" to 20,
        "ഉടൻ" to 15,              // Malayalam: Immediately
        "तुरंत" to 15              // Hindi: Immediately
    )

    fun analyzeTranscript(
        originalText: String,
        englishText: String,
        languageCode: String
    ): ThreatAnalysisResult {
        val combinedLower = "$originalText $englishText".lowercase()
        val matched = mutableListOf<String>()

        var authorityScore = 0
        var financialScore = 0
        var courierUtilityScore = 0
        var urgencyScore = 0

        for ((term, weight) in authorityImpersonationTerms) {
            if (combinedLower.contains(term)) {
                authorityScore += weight
                matched.add(term.uppercase())
            }
        }

        for ((term, weight) in financialBankingTerms) {
            if (combinedLower.contains(term)) {
                financialScore += weight
                matched.add(term.uppercase())
            }
        }

        for ((term, weight) in courierAndUtilityTerms) {
            if (combinedLower.contains(term)) {
                courierUtilityScore += weight
                matched.add(term.uppercase())
            }
        }

        for ((term, weight) in urgencyCoercionModifiers) {
            if (combinedLower.contains(term)) {
                urgencyScore += weight
            }
        }

        // Compounding intent bonus when multiple scam vectors appear together
        val rawTotal = authorityScore + financialScore + courierUtilityScore + urgencyScore
        val finalScore = rawTotal.coerceIn(0, 99)

        val category = when {
            authorityScore >= financialScore && authorityScore >= courierUtilityScore && authorityScore > 0 ->
                "Digital Arrest / Authority Impersonation"
            financialScore >= authorityScore && financialScore >= courierUtilityScore && financialScore > 0 ->
                "Banking / OTP Phishing Fraud"
            courierUtilityScore > 0 ->
                "Courier / Utility Disconnect Scam"
            else ->
                "Normal Conversation"
        }

        val riskLevel = when {
            finalScore >= 70 -> RiskLevel.CRITICAL_SCAM
            finalScore >= 35 -> RiskLevel.SUSPICIOUS
            else -> RiskLevel.SAFE
        }

        return ThreatAnalysisResult(
            score = finalScore,
            riskLevel = riskLevel,
            detectedCategory = category,
            matchedIndicators = matched.distinct().take(4),
            originalTranscript = originalText,
            englishTranscript = englishText,
            languageCode = languageCode
        )
    }
}