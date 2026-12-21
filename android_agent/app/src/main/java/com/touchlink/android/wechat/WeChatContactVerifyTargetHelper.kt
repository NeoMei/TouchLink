package com.touchlink.android.wechat

data class WeChatContactVerifyLaunchSpec(
    val role: ContactVerificationRole,
    val targetDisplayName: String = "",
    val expectedStableContactId: String = "",
    val pairingCode: String = "",
)

data class WeChatContactVerifyUiInputs(
    val role: ContactVerificationRole,
    val customerWechatId: String = "",
    val pairingCode: String = "",
)

object WeChatContactVerifyTargetHelper {
    fun parseRole(roleWire: String?): ContactVerificationRole {
        val clean = roleWire.orEmpty().trim().lowercase()
        return if (clean == ContactVerificationRole.MANAGER.wire) {
            ContactVerificationRole.MANAGER
        } else {
            ContactVerificationRole.CUSTOMER
        }
    }

    /**
     * Switches between customer and manager verification roles, clearing the previous
     * role's transient input so customer target and manager pairing state never leak across roles.
     */
    fun switchRole(
        nextRoleWire: String?,
        customerWechatId: String,
        pairingCode: String,
    ): WeChatContactVerifyUiInputs {
        val role = parseRole(nextRoleWire)
        return when (role) {
            ContactVerificationRole.MANAGER -> WeChatContactVerifyUiInputs(
                role = ContactVerificationRole.MANAGER,
                customerWechatId = "",
                pairingCode = pairingCode,
            )
            ContactVerificationRole.CUSTOMER -> WeChatContactVerifyUiInputs(
                role = ContactVerificationRole.CUSTOMER,
                customerWechatId = customerWechatId,
                pairingCode = "",
            )
        }
    }

    fun buildLaunchSpec(
        roleWire: String?,
        customerWechatId: String,
        pairingCode: String,
    ): WeChatContactVerifyLaunchSpec {
        val role = parseRole(roleWire)
        return when (role) {
            ContactVerificationRole.MANAGER -> WeChatContactVerifyLaunchSpec(
                role = ContactVerificationRole.MANAGER,
                targetDisplayName = "",
                expectedStableContactId = "",
                pairingCode = pairingCode.trim(),
            )
            ContactVerificationRole.CUSTOMER -> WeChatContactVerifyLaunchSpec(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = "",
                expectedStableContactId = customerWechatId.trim(),
                pairingCode = "",
            )
        }
    }

    fun fromIntentExtras(
        roleWire: String?,
        targetDisplayName: String?,
        expectedStableContactId: String?,
        pairingCode: String?,
    ): WeChatContactVerifyLaunchSpec {
        val role = parseRole(roleWire)
        return when (role) {
            ContactVerificationRole.MANAGER -> WeChatContactVerifyLaunchSpec(
                role = ContactVerificationRole.MANAGER,
                targetDisplayName = "",
                expectedStableContactId = "",
                pairingCode = pairingCode.orEmpty().trim(),
            )
            ContactVerificationRole.CUSTOMER -> WeChatContactVerifyLaunchSpec(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = targetDisplayName.orEmpty().trim(),
                expectedStableContactId = expectedStableContactId.orEmpty().trim(),
                pairingCode = "",
            )
        }
    }

    fun ocrTargetForMode(
        ocrMode: String,
        explicitExtraTarget: String?,
        persistedBackfillTarget: String?,
    ): String {
        val cleanMode = ocrMode.trim()
        if (cleanMode != "chat") {
            return ""
        }
        return explicitExtraTarget.orEmpty().trim().ifBlank {
            persistedBackfillTarget.orEmpty().trim()
        }
    }
}
