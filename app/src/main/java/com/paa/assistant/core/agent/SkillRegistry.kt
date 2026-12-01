package com.paa.assistant.core.agent

import com.paa.assistant.core.skills.AlarmSkill
import com.paa.assistant.core.skills.CallSkill
import com.paa.assistant.core.skills.MessageSkill
import javax.inject.Inject
import javax.inject.Singleton

/** Which skill runs which action. Later tasks add skills to the constructor and the `when`. */
@Singleton
class SkillRegistry @Inject constructor(
    private val message: MessageSkill,
    private val alarm: AlarmSkill,
    private val call: CallSkill,
    private val openApp: com.paa.assistant.core.skills.OpenAppSkill,
    private val sos: com.paa.assistant.core.skills.SosSkill,
    private val sms: com.paa.assistant.core.skills.SmsSkill,
    private val email: com.paa.assistant.core.skills.EmailSkill,
    private val payment: com.paa.assistant.core.skills.PaymentSkill,
    private val codOrder: com.paa.assistant.core.skills.CodOrderSkill,
    private val aiCall: com.paa.assistant.core.skills.AiCallSkill,
) {
    @Suppress("UNCHECKED_CAST")
    fun forAction(a: Action): Skill<Action>? = when (a) {
        is Action.SendMessage -> message
        is Action.SetAlarm -> alarm
        is Action.PlaceCall -> call
        is Action.OpenApp -> openApp
        is Action.Sos -> sos
        is Action.SendSms -> sms
        is Action.SendEmail -> email
        is Action.PlaceOrder -> payment
        is Action.PlaceCodOrder -> codOrder
        is Action.AiCall -> aiCall
        else -> null
    } as Skill<Action>?
}
