package com.paa.assistant.core.agent

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** How much harm an action can do; [Guard] decides by tier. */
enum class RiskTier { READ, PRIVATE_REVERSIBLE, OUTWARD, MONEY, SOS }

/** A typed thing PAA can do. Every skill takes one; every run goes through the Executor. */
sealed class Action(val tier: RiskTier) {
    /** One line shown to the owner on the confirm screen, built from typed fields only (never model text). */
    abstract fun summary(): String

    data class OpenApp(val packageName: String, val label: String) : Action(RiskTier.READ) {
        override fun summary() = "Open $label"
    }
    data class SetAlarm(val atMillis: Long, val label: String) : Action(RiskTier.PRIVATE_REVERSIBLE) {
        override fun summary() = "Alarm \"$label\" at ${fmt(atMillis)}"
    }
    data class SendMessage(val app: String, val contactId: String, val contactName: String, val body: String) :
        Action(RiskTier.OUTWARD) { override fun summary() = "$app to $contactName: \"$body\"" }
    data class SendSms(val number: String, val contactName: String, val body: String) : Action(RiskTier.OUTWARD) {
        override fun summary() = "SMS to $contactName: \"$body\""
    }
    data class SendEmail(val to: String, val subject: String, val body: String) : Action(RiskTier.OUTWARD) {
        override fun summary() = "Email to $to: \"$subject\""
    }
    data class PlaceCall(val number: String, val contactName: String) : Action(RiskTier.OUTWARD) {
        override fun summary() = "Call $contactName"
    }
    /** [upiApp]: package of the UPI app to open for the owner (null = the merchant app's own payment step). */
    data class PlaceOrder(val app: String, val cartSummary: String, val amountPaise: Long, val upiApp: String? = null) :
        Action(RiskTier.MONEY) {
        override fun summary() = "Order on $app: $cartSummary — ₹${rupees(amountPaise)}"
    }
    /** Place the whole cart of a shop (via the laptop's PAA Shopper) with cash on delivery, for exactly [totalPaise]. */
    data class PlaceCodOrder(val appKey: String, val appLabel: String, val totalPaise: Long, val breakdown: String) :
        Action(RiskTier.MONEY) {
        override fun summary() = "Cash on delivery order on $appLabel — ₹${rupees(totalPaise)} ($breakdown). Everything in your $appLabel cart."
    }
    /** P4-T6: the laptop's AI agent calls [number] and conveys only [brief] (says it's an AI; shares nothing personal). */
    /** [brief]: the laptop's worked-out instructions for the caller; [plan]: one line of it for the owner to confirm. */
    data class AiCall(val number: String, val contactName: String, val brief: String, val plan: String = brief,
                      val language: String = "english") : Action(RiskTier.OUTWARD) {
        override fun summary() = "AI call to $contactName — it will: $plan\n(It says it's an AI calling for you and shares nothing personal.)"
    }
    data class Sos(val reason: String) : Action(RiskTier.SOS) { override fun summary() = "SOS" }
    // later phases add more subclasses here
}

private fun fmt(atMillis: Long): String =
    SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH).format(Date(atMillis))

private fun rupees(paise: Long): String = String.format(Locale.ENGLISH, "%.2f", paise / 100.0)
