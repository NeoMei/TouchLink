package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.math.abs

enum class HistoryMediaBoundaryStatus {
    UNIQUE_COMPLETE,
    NONE,
    DUPLICATE_OR_AMBIGUOUS,
}

enum class MediaProbeStage {
    NONE,
    INPUT_BAR_MEASURE,
    COARSE_COMPONENT,
    MEDIA_BOUNDS_OR_CLIP,
    MEDIA_STRUCTURE,
    MEDIA_OCR_OVERLAP,
    AVATAR_SEARCH,
    AVATAR_STRUCTURE,
    AVATAR_OCR_OVERLAP,
    MULTI_CANDIDATE,
    TRAILING_OR_BOTTOM,
    ENGINE_BASELINE,
}

enum class MediaProbeRejectReason {
    NONE,
    MEAS_INVALID_FRAME,
    MEAS_CANCELLED,
    MEAS_NOT_CHAT_SCREEN,
    MEAS_BAND_TOO_SMALL,
    MEAS_CANVAS_UNSTABLE,
    NO_COARSE_COMPONENT,
    COARSE_OUT_OF_LANE,
    COARSE_TOO_SMALL,
    CONTOUR_TRIM_FAILED,
    MEDIA_TOO_SMALL,
    MEDIA_NORM_BOUNDS_OUT,
    TRUNCATED_BAND_OR_INPUT_BAR,
    TRUNCATED_FRAME_EDGE,
    CLIPPED_ABOVE_OR_BELOW_DIRTY,
    MEDIA_RIGHT_NOT_CANVAS,
    MEDIA_INTERIOR_OR_EDGE_WEAK,
    MEDIA_OCR_OVERLAP,
    AVATAR_MISSING,
    AVATAR_SHAPE_OR_ALIGN,
    AVATAR_OCR_OVERLAP,
    AVATAR_OCR_EDGE_TOUCH,
    AVATAR_OCR_OUTER_TOUCH,
    AVATAR_OCR_INNER_NO_SILHOUETTE,
    AVATAR_OCR_CROSS_OUT,
    AVATAR_OCR_LONG_TEXT,
    AVATAR_OCR_EDGE_OVERSIZE,
    AVATAR_OCR_LARGE_BOX,
    AVATAR_OCR_SILHOUETTE_LARGE_BOX,
    AVATAR_OCR_SILHOUETTE_LOW_TEXTURE,
    AVATAR_OCR_INTERNAL,
    AVATAR_OCR_RISK,
    AVATAR_OCR_MULTIPLE,
    AVATAR_ISOLATION_OR_FILL,
    MULTI_CANDIDATE,
    TRAILING_OR_BOTTOM,
    ENGINE_LOW_CONF_INBOUND,
    ENGINE_NO_UNCERTAIN_HISTORY,
    ENGINE_ABOVE_NOT_ONLY_RIGHT,
    ENGINE_NO_BLURRED_RIGHT_ABOVE,
    ENGINE_RISK_SIGNAL,
    ENGINE_NOT_ELIGIBLE,
    ENGINE_NO_MEDIA_OBS,
}

enum class MediaProbeInputBarCategory {
    UNMEASURED,
    PIXEL_AND_OCR,
    PIXEL_ONLY,
    OCR_ONLY_NO_PIXEL,
    NONE_FALLBACK,
}

enum class MediaProbeInputTopBucket {
    NONE,
    LT_865,
    B865_904,
    B905_965,
    GT_965,
}

enum class MediaProbeCandidateBucket {
    ZERO,
    COARSE_1_VALID_0,
    COARSE_2_PLUS_VALID_0,
    VALID_1,
    VALID_2_PLUS,
}

enum class MediaProbeFrameAspectBucket {
    UNKNOWN,
    LANDSCAPE_OR_SQ,
    PORTRAIT_COMPACT,
    PORTRAIT_STD,
    PORTRAIT_TALL,
    PORTRAIT_ULTRA_TALL,
}

enum class MediaProbeFrameMarginBucket {
    UNKNOWN,
    NORMAL_CANVAS,
    BOTTOM_DARK_ONLY,
    TOP_DARK_BAR,
    SIDE_DARK_PILLAR,
    TOP_AND_SIDE_DARK,
    MARGIN_NON_UNIFORM,
}

enum class MediaProbeEngineDelivery {
    ATTACHED_TO_ENGINE,
    OBS_NULL_MEAS_FAILED,
    DROPPED_OR_UNATTACHED,
}

data class HistoryMediaBaselineProbe(
    val stage: MediaProbeStage = MediaProbeStage.NONE,
    val reason: MediaProbeRejectReason = MediaProbeRejectReason.NONE,
    val inputBarCategory: MediaProbeInputBarCategory = MediaProbeInputBarCategory.UNMEASURED,
    val inputTopBucket: MediaProbeInputTopBucket = MediaProbeInputTopBucket.NONE,
    val candidateBucket: MediaProbeCandidateBucket = MediaProbeCandidateBucket.ZERO,
    val aspectBucket: MediaProbeFrameAspectBucket = MediaProbeFrameAspectBucket.UNKNOWN,
    val marginBucket: MediaProbeFrameMarginBucket = MediaProbeFrameMarginBucket.UNKNOWN,
)

data class TrailingHistoryRowObservation(
    val boundsPx: IntArray,
    val boundsNorm: IntArray,
    val textHash: String,
    val samples: IntArray,
    val meanLumaDiffFromCanvas: Int,
    val strokeDensityPct: Int,
    val canonicalTextHash: String = "",
) {
    constructor(
        boundsPx: IntArray,
        boundsNorm: IntArray,
        textHash: String,
        samples: IntArray,
        meanLumaDiffFromCanvas: Int,
        strokeDensityPct: Int,
    ) : this(
        boundsPx = boundsPx,
        boundsNorm = boundsNorm,
        textHash = textHash,
        samples = samples,
        meanLumaDiffFromCanvas = meanLumaDiffFromCanvas,
        strokeDensityPct = strokeDensityPct,
        canonicalTextHash = "",
    )
}

data class AvatarSilhouetteProof(
    val avatarWidthPx: Int,
    val avatarHeightPx: Int,
    val mediaHeightPx: Int,
    val topOffsetDiffPx: Int,
    val avatarMediaGapPx: Int,
    val minEdgeFgPct: Int,
    val maxOuterCornerFgCount: Int,
    val maxMidCornerFgPct: Int,
    val minInnerCornerFgPct: Int,
    val maxInnerCornerFgPct: Int,
    val outerRingClean: Boolean,
    val interiorNonCanvasPct: Int,
    val outsideOcrNonCanvasPct: Int,
    val interiorColorClusterCount: Int,
    val interiorColorSpan: Int,
    val interiorLumaSpread: Int,
    val interiorDistinctClusterCount: Int = interiorColorClusterCount,
    val interiorNonDominantFgCount: Int = 0,
    val interiorOutsideOcrFgCount: Int = 0,
    val fullGridSampleCount: Int = 0,
    val fullGridNonCanvasPct: Int = 0,
    val fullGridMinQuadrantNonCanvasPct: Int = 0,
    val fullGridActiveMultiToneQuadrants: Int = 0,
    val fullGridClusterCount: Int = 0,
    val fullGridSignificantClusterCount: Int = 0,
    val fullGridDominantClusterPct: Int = 100,
    val fullGridTopTwoClustersPct: Int = 100,
    val fullGridOpponentColorSpan: Int = 0,
    val fullGridFlatCount: Int = 100,
    val fullGridSmoothLinearCount: Int = 0,
    val fullGridNonLinearTextureCount: Int = 0,
    val fullGridTextureClusterCount: Int = 0,
    val fullGridTextureTopOnePct: Int = 100,
    val fullGridTextureTopTwoPct: Int = 100,
    val fullGridMaxPeriodicMatchPct: Int = 100,
    val dominantDispersedProof: AvatarDominantDispersedTextureProof? = null,
) {
    internal fun hasBaseOversizeNaturalTextureFields(): Boolean =
        fullGridSampleCount >= 144 &&
            fullGridNonCanvasPct >= 75 &&
            fullGridMinQuadrantNonCanvasPct >= 50 &&
            fullGridActiveMultiToneQuadrants >= 3 &&
            fullGridClusterCount >= 8 &&
            fullGridSignificantClusterCount >= 5 &&
            fullGridOpponentColorSpan >= 48 &&
            fullGridFlatCount <= 20 &&
            (fullGridFlatCount + fullGridSmoothLinearCount) <= 64 &&
            fullGridNonLinearTextureCount >= 36 &&
            fullGridTextureClusterCount >= 10 &&
            (dominantDispersedProof == null ||
                (!dominantDispersedProof.hasOverlayTextBannerOrFlatCard &&
                    !dominantDispersedProof.hasAxisAlignedPeriodicPattern &&
                    dominantDispersedProof.hasSmoothMacroTexture()))

    internal fun hasOversizeNaturalTextureProofFields(): Boolean =
        hasBaseOversizeNaturalTextureFields() &&
            fullGridDominantClusterPct <= 42 &&
            fullGridTopTwoClustersPct <= 65 &&
            fullGridTextureTopOnePct <= 32 &&
            fullGridTextureTopTwoPct <= 50 &&
            fullGridMaxPeriodicMatchPct <= 68

    internal fun hasAnyOversizeNaturalTextureProofFields(): Boolean =
        hasOversizeNaturalTextureProofFields() ||
            (dominantDispersedProof?.isValid(this) == true)
}

data class HistoryMediaBoundaryObservation(
    val status: HistoryMediaBoundaryStatus,
    val candidateCount: Int,
    val frameWidthPx: Int,
    val frameHeightPx: Int,
    val avatarBoundsPx: IntArray,
    val mediaBoundsPx: IntArray,
    val avatarBoundsNorm: IntArray,
    val mediaBoundsNorm: IntArray,
    val hasNeutralBottomWhitespace: Boolean,
    val bottomWhitespacePx: Int,
    val avatarInnerSamples: IntArray,
    val mediaInnerSamples: IntArray,
    val hasUnexplainedContentBelowMedia: Boolean = false,
    val hasInputBarStructure: Boolean = false,
    val inputBarTopPx: Int = 0,
    val trailingRow: TrailingHistoryRowObservation? = null,
    val rejectReasonCode: String = "",
    internal val baselineProbe: HistoryMediaBaselineProbe? = null,
    internal val ignoredAvatarTextureOcrBoundsNorm: IntArray? = null,
    internal val ignoredAvatarTextureOcrTextHash: String = "",
    internal val avatarSilhouetteProof: AvatarSilhouetteProof? = null,
    // Separate from the stricter history-import policy. Only the direct receipt check can use this.
    internal val coveredSelfTopNorm: Int? = null,
) {
    private fun hasValidBaseRoundedSilhouetteGeometry(proof: AvatarSilhouetteProof): Boolean {
        if (status != HistoryMediaBoundaryStatus.UNIQUE_COMPLETE ||
            candidateCount != 1 ||
            !hasInputBarStructure ||
            !hasNeutralBottomWhitespace ||
            hasUnexplainedContentBelowMedia ||
            frameWidthPx < 200 ||
            frameHeightPx < 300 ||
            avatarBoundsNorm.size != 4 ||
            mediaBoundsNorm.size != 4 ||
            avatarInnerSamples.size < 36 ||
            mediaInnerSamples.size < 64
        ) {
            return false
        }
        if (avatarBoundsNorm[0] !in 8..95 ||
            avatarBoundsNorm[2] > 210 ||
            mediaBoundsNorm[0] !in 105..265 ||
            mediaBoundsNorm[2] > 780 ||
            avatarBoundsNorm[2] >= mediaBoundsNorm[0]
        ) {
            return false
        }
        val minSide = minOf(proof.avatarWidthPx, proof.avatarHeightPx)
        val maxSide = maxOf(proof.avatarWidthPx, proof.avatarHeightPx)
        if (minSide < 36 ||
            abs(proof.avatarWidthPx - proof.avatarHeightPx) > maxOf(4, (maxSide * 10) / 100) ||
            proof.mediaHeightPx < (proof.avatarHeightPx * 12) / 10 ||
            proof.topOffsetDiffPx > maxOf(4, (proof.avatarHeightPx * 10) / 100) ||
            proof.avatarMediaGapPx < maxOf(8, frameWidthPx / 100)
        ) {
            return false
        }
        return proof.outerRingClean &&
            proof.minEdgeFgPct >= 75 &&
            proof.maxOuterCornerFgCount == 0 &&
            proof.maxMidCornerFgPct <= 25 &&
            proof.minInnerCornerFgPct in 35..85 &&
            proof.maxInnerCornerFgPct in 35..85 &&
            (proof.minInnerCornerFgPct - proof.maxMidCornerFgPct) >= 25 &&
            (proof.maxInnerCornerFgPct - proof.minInnerCornerFgPct) <= 25
    }

    internal fun hasValidOutsideOcrRoundedAvatarSilhouetteProof(): Boolean {
        val proof = avatarSilhouetteProof ?: return false
        if (!hasValidBaseRoundedSilhouetteGeometry(proof)) return false
        if (avatarInnerSamples.take(36).distinct().size < 2) return false
        val hasMultiToneInterior = proof.interiorColorClusterCount >= 2 ||
            (proof.interiorDistinctClusterCount >= 6 &&
                proof.interiorOutsideOcrFgCount > 0 &&
                proof.interiorNonDominantFgCount >= maxOf(6, proof.interiorOutsideOcrFgCount / 4))
        return proof.interiorNonCanvasPct >= 75 &&
            proof.outsideOcrNonCanvasPct >= 70 &&
            hasMultiToneInterior &&
            (proof.interiorColorSpan >= 28 || proof.interiorLumaSpread >= 18)
    }

    internal fun hasValidOversizeNaturalAvatarSilhouetteProof(): Boolean {
        val proof = avatarSilhouetteProof ?: return false
        if (!hasValidBaseRoundedSilhouetteGeometry(proof)) return false
        val balancedOk = proof.hasOversizeNaturalTextureProofFields() &&
            AvatarNaturalTextureAnalyzer.hasValidBalancedSamples(avatarInnerSamples)
        if (balancedOk) return true
        val dispersedProof = proof.dominantDispersedProof ?: return false
        return dispersedProof.isValid(proof) &&
            AvatarNaturalTextureAnalyzer.hasValidDominantDispersedSamples(avatarInnerSamples)
    }

    internal fun hasValidRoundedAvatarSilhouetteProof(): Boolean =
        hasValidOutsideOcrRoundedAvatarSilhouetteProof() || hasValidOversizeNaturalAvatarSilhouetteProof()
}

data class OcrLineBlock(
    val text: String,
    val boundsNorm: IntArray, // [x1, y1, x2, y2] normalized 0..1000
    val confidence: Float = 1.0f,
    val bubbleId: String = "",
    val bubbleBoundsNorm: IntArray? = null,
    val hasBubbleContainerProof: Boolean = false,
    val secondaryText: String = "",
    val secondaryConfidence: Float = 0.0f,
    internal val recheckedMeId: String = "",
    internal val recheckedProfileId: String = "",
    internal val recheckedProfileTitle: String = "",
    internal val profileTitleRecheckState: String = "",
    internal val recheckedMeMenuLandmark: String = "",
    internal val menuRegionRecheckState: String = "",
    internal val menuNonMeContextSource: String = "",
    internal val secondPassDiagState: String = "",
    internal val historyMediaBoundaryObservation: HistoryMediaBoundaryObservation? = null,
    internal val historyMediaBaselineProbe: HistoryMediaBaselineProbe? = null,
    internal val provenBubbleSide: Int = 0,
    internal val anchorPrimaryText: String = "",
    val mlkitCropCorroborated: Boolean = false,
) {
    // Preserve 18-arg positional call sites used by external acceptance probes.
    constructor(
        text: String,
        boundsNorm: IntArray,
        confidence: Float,
        bubbleId: String,
        bubbleBoundsNorm: IntArray?,
        hasBubbleContainerProof: Boolean,
        secondaryText: String,
        secondaryConfidence: Float,
        recheckedMeId: String,
        recheckedProfileId: String,
        recheckedProfileTitle: String,
        profileTitleRecheckState: String,
        recheckedMeMenuLandmark: String,
        menuRegionRecheckState: String,
        menuNonMeContextSource: String,
        secondPassDiagState: String,
        historyMediaBoundaryObservation: HistoryMediaBoundaryObservation?,
        historyMediaBaselineProbe: HistoryMediaBaselineProbe?,
    ) : this(
        text = text,
        boundsNorm = boundsNorm,
        confidence = confidence,
        bubbleId = bubbleId,
        bubbleBoundsNorm = bubbleBoundsNorm,
        hasBubbleContainerProof = hasBubbleContainerProof,
        secondaryText = secondaryText,
        secondaryConfidence = secondaryConfidence,
        recheckedMeId = recheckedMeId,
        recheckedProfileId = recheckedProfileId,
        recheckedProfileTitle = recheckedProfileTitle,
        profileTitleRecheckState = profileTitleRecheckState,
        recheckedMeMenuLandmark = recheckedMeMenuLandmark,
        menuRegionRecheckState = menuRegionRecheckState,
        menuNonMeContextSource = menuNonMeContextSource,
        secondPassDiagState = secondPassDiagState,
        historyMediaBoundaryObservation = historyMediaBoundaryObservation,
        historyMediaBaselineProbe = historyMediaBaselineProbe,
        provenBubbleSide = 0,
    )

    // Preserve 17-arg Java call sites used by external acceptance probes.
    constructor(
        text: String,
        boundsNorm: IntArray,
        confidence: Float,
        bubbleId: String,
        bubbleBoundsNorm: IntArray?,
        hasBubbleContainerProof: Boolean,
        secondaryText: String,
        secondaryConfidence: Float,
        recheckedMeId: String,
        recheckedProfileId: String,
        recheckedProfileTitle: String,
        profileTitleRecheckState: String,
        recheckedMeMenuLandmark: String,
        menuRegionRecheckState: String,
        secondPassDiagState: String,
        historyMediaBoundaryObservation: HistoryMediaBoundaryObservation?,
        historyMediaBaselineProbe: HistoryMediaBaselineProbe?,
    ) : this(
        text = text,
        boundsNorm = boundsNorm,
        confidence = confidence,
        bubbleId = bubbleId,
        bubbleBoundsNorm = bubbleBoundsNorm,
        hasBubbleContainerProof = hasBubbleContainerProof,
        secondaryText = secondaryText,
        secondaryConfidence = secondaryConfidence,
        recheckedMeId = recheckedMeId,
        recheckedProfileId = recheckedProfileId,
        recheckedProfileTitle = recheckedProfileTitle,
        profileTitleRecheckState = profileTitleRecheckState,
        recheckedMeMenuLandmark = recheckedMeMenuLandmark,
        menuRegionRecheckState = menuRegionRecheckState,
        menuNonMeContextSource = "",
        secondPassDiagState = secondPassDiagState,
        historyMediaBoundaryObservation = historyMediaBoundaryObservation,
        historyMediaBaselineProbe = historyMediaBaselineProbe,
    )
}

data class ChatBackfillMessage(
    val text: String,
    val direction: String, // strictly "inbound" for customer messages
    val msgType: String,   // text | non_text
    val sourceMsgId: String,
    val dedupeKey: String,
    val sectionTimeHint: String,
    val bounds: IntArray,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("content_text", text)
        put("direction", direction)
        put("msg_type", msgType)
        put("source_msg_id", sourceMsgId)
        put("dedupe_key", dedupeKey)
        put("section_time", sectionTimeHint)
        put("bounds", JSONArray().apply { bounds.forEach { put(it) } })
    }
}

data class BackfillContextItem(
    val side: WeChatChatBackfillVerifier.ChatBubbleSide,
    val text: String,
    val sectionTimeHint: String = "",
    val sourceMsgId: String = "",
    val dedupeKey: String = "",
    internal val canonicalText: String = "",
)

data class ChatBackfillExtractResult(
    val ok: Boolean,
    val errorCode: String = "",
    val errorReasonZh: String = "",
    val targetCustomerName: String = "",
    val observedHeaderTitle: String = "",
    val sourceMode: String = "", // real_device_a11y | real_device_ocr
    val verifiedWechatId: String = "",
    val inboundMessages: List<ChatBackfillMessage> = emptyList(),
    val skippedSelfCount: Int = 0,
    val skippedSystemCount: Int = 0,
    val isGroupDetected: Boolean = false,
    val verifiedStableContactId: String = "",
    val scopeKey: String = "",
    val viewportItems: List<BackfillContextItem> = emptyList(),
    val subscriptionId: String = "",
    val bindingVersion: Int? = null,
    val managedProfileActive: Boolean = false,
) {
    fun bindingSnapshot(): WeChatBindingSnapshot = WeChatBindingSnapshot(
        subscriptionId = subscriptionId.trim(),
        bindingVersion = bindingVersion?.takeIf { it > 0 },
        managedProfileActive = managedProfileActive,
    )

    fun toWirePayload(
        androidUserId: Int = 0,
        captureConsentMode: String = "a11y_visible",
        windowId: Int = -1,
        verifiedContact: VerifiedContactSession? = null,
    ): JSONObject = JSONObject().apply {
        val snap = bindingSnapshot()
        snap.validationError()?.let { (code, reason) ->
            throw IllegalStateException("$code: $reason")
        }
        val scopedContact = verifiedContact?.takeIf { it.matchesBindingSnapshot(snap) }
        val contactVerifiedFromSession = scopedContact != null &&
            scopedContact.cloneSlot == WeChatSlot.PRIMARY.wire &&
            scopedContact.primaryWechatId == verifiedWechatId &&
            scopedContact.stableContactId.isNotBlank() &&
            (
                WeChatInAppAccountDetector.titlesMatch(scopedContact.displayTitle, observedHeaderTitle) ||
                    WeChatInAppAccountDetector.titlesMatch(scopedContact.chatWindowTitle, observedHeaderTitle) ||
                    (scopedContact.profileNickname.isNotBlank() &&
                        WeChatInAppAccountDetector.titlesMatch(scopedContact.profileNickname, observedHeaderTitle))
                )
        val resolvedStableContactId = when {
            contactVerifiedFromSession -> scopedContact!!.stableContactId.trim()
            scopedContact == null && verifiedStableContactId.isNotBlank() -> verifiedStableContactId.trim()
            else -> ""
        }
        val contactVerified = resolvedStableContactId.isNotBlank()
        if (snap.cleanSubscriptionId.isNotEmpty() && snap.validBindingVersion != null) {
            put("subscription_id", snap.cleanSubscriptionId)
            put("binding_version", snap.validBindingVersion)
        }
        put("pkg", WECHAT_PACKAGE)
        put("clone_slot", WeChatSlot.PRIMARY.wire)
        put("wechat_clone_slot", WeChatSlot.PRIMARY.wire)
        put("android_user_id", androidUserId)
        put("is_clone", false)
        put("is_group", isGroupDetected)
        put("target_customer_name", targetCustomerName)
        put("observed_header_title", observedHeaderTitle)
        put("verified_wechat_id", verifiedWechatId)
        put("source_mode", sourceMode)
        put(
            "source_proof",
            if (sourceMode == "real_device_ocr") "media_projection_local_ocr" else "a11y_chat_visible",
        )
        put("capture_consent_mode", captureConsentMode)
        put("window_id", windowId)
        put("history_only", true)
        put("auto_reply_allowed", false)
        put("stable_contact_id_verified", contactVerified)
        put("stable_contact_id", resolvedStableContactId)
        put("identity_confidence", if (contactVerified) "verified_device" else "unverified")
        put("skipped_self_count", skippedSelfCount)
        put("skipped_system_count", skippedSystemCount)
        put(
            "messages",
            JSONArray().apply {
                inboundMessages.forEach { put(it.toJson()) }
            },
        )
    }
}

data class MeTabOcrResult(
    val ok: Boolean,
    val observedWechatId: String = "",
    val errorCode: String = "",
    val reasonZh: String = "",
)

/**
 * Deterministic, fail-closed verifier and extractor for user-initiated single private-chat
 * verification & historical backfill from Main WeChat (u0).
 *
 * Enforces:
 * 1. Main WeChat (u0) in-app verified WeChat ID + zero clone / chooser signals.
 * 2. Exact single private-chat header match (never group chat, never generic title).
 * 3. Geometric bubble direction separation: left-aligned inbound customer messages ONLY;
 *    right-aligned self-sent messages and centered system timestamps are excluded.
 * 4. Nickname is NEVER promoted to stable_contact_id.
 */
object WeChatChatBackfillVerifier {
    private val NON_HEADER_LABELS = setOf(
        "返回",
        "Navigate up",
        "Back",
        "更多功能按钮",
        "聊天信息",
        "更多",
        "语音",
        "按住 说话",
        "发送",
        "Send",
        "表情",
        "切换到按住说话",
        "切换到键盘",
        "微信",
        "WeChat",
    )

    private val NON_MESSAGE_CHROME = setOf(
        "微信",
        "通讯录",
        "发现",
        "我",
        "搜索",
        "返回",
        "更多功能按钮",
        "聊天信息",
        "发送",
        "Send",
        "按住 说话",
        "表情",
        "更多",
        "切换到按住说话",
        "切换到键盘",
    )

    internal const val MIN_OCR_CONFIDENCE = 0.70f

    internal fun hasValidHighConfidence(confidence: Float): Boolean =
        confidence.isFinite() && confidence in MIN_OCR_CONFIDENCE..1.0f

    internal fun isEligibleForSecondPass(confidence: Float): Boolean =
        confidence.isFinite() && confidence > 0.0f && confidence < MIN_OCR_CONFIDENCE

    private val WECHAT_ID_LABEL_ONLY_REGEX = Regex(
        "^(微信号|WeChat\\s*ID)(\\s*)[：:]?$",
        RegexOption.IGNORE_CASE,
    )
    private val WECHAT_ID_LABEL_WITH_BODY_REGEX = Regex(
        "^(微信号|WeChat\\s*ID)(\\s*)[：:](\\s*)(.+)$",
        RegexOption.IGNORE_CASE,
    )

    internal fun foldWechatIdLabelColonForMatch(text: String): String? {
        val t = text.trim()
        WECHAT_ID_LABEL_WITH_BODY_REGEX.matchEntire(t)?.let { m ->
            return "${m.groupValues[1]}${m.groupValues[2]}:${m.groupValues[3]}${m.groupValues[4]}"
        }
        WECHAT_ID_LABEL_ONLY_REGEX.matchEntire(t)?.let { m ->
            val hasColon = t.endsWith(":") || t.endsWith("：")
            return if (hasColon) "${m.groupValues[1]}${m.groupValues[2]}:" else "${m.groupValues[1]}${m.groupValues[2]}"
        }
        return null
    }

    private fun canonicalizeTimeBarForCorroboration(text: String): String =
        text.trim().replace('：', ':').replace(Regex("\\s+"), "")

    /**
     * Secondary-pass verified centered time bar text.
     * Handles primary OCR gluing 1-2 stray digit/stroke glyphs onto a valid minute-precision time bar
     * (e.g. primary "昨天 13:561" vs secondary "昨天 13:56"). WeChat time bars never carry seconds,
     * so a trailing suffix after a complete valid time bar is OCR stroke noise. Returns the canonical
     * secondary text so baseline and live-step anchors hash the identical time string.
     */
    internal fun resolveCorroboratedTimeBarText(block: OcrLineBlock): String? {
        // Only correct primary text that fails TIME_BAR_REGEX; keep valid primary strings verbatim.
        if (TIME_BAR_REGEX.matches(block.text.trim())) return null
        if (hasBubbleContainerEvidence(block)) return null
        val b = block.boundsNorm
        if (b.size != 4 || b[0] < 250 || b[2] > 750) return null
        if (!hasValidHighConfidence(block.secondaryConfidence)) return null
        val secondary = block.secondaryText.trim().replace('：', ':').replace(Regex("\\s+"), " ")
        if (!TIME_BAR_REGEX.matches(secondary)) return null
        val primary = block.text.trim()
        if (primary.isEmpty()) return null
        val pCompact = canonicalizeTimeBarForCorroboration(primary)
        val sCompact = canonicalizeTimeBarForCorroboration(secondary)
        if (primary == secondary || pCompact == sCompact) return sCompact
        val prefixOk = if (pCompact.startsWith(sCompact)) {
            val suffix = pCompact.removePrefix(sCompact)
            suffix.length in 1..2 && suffix.all { ch -> ch in '0'..'9' || ch == '|' || ch == 'l' || ch == 'I' }
        } else {
            false
        }
        // ML Kit Chinese OCR sometimes misreads the small grey prefix "昨天" as latin glyphs (e.g. "BEF 23:30",
        // "BE 23:47") while reading the "HH:MM" time accurately. If the high-confidence secondary pass reads a full
        // canonical date/time bar whose trailing HH:MM matches the primary's trailing HH:MM, corroborate the time bar.
        val timeOnlyAtEnd = Regex("(?:\\d{1,2}:\\d{2})$")
        val pTime = timeOnlyAtEnd.find(pCompact)?.value
        val sTime = timeOnlyAtEnd.find(sCompact)?.value
        val prefixGlyphOk = pTime != null && pTime == sTime &&
            pCompact.length - pTime.length <= 3 &&
            sCompact.length >= pTime.length + 2
        if (!prefixOk && !prefixGlyphOk) return null
        return sCompact
    }

    private fun isCjkIdeographChar(ch: Char): Boolean {
        val cp = ch.code
        return cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0xF900..0xFAFF
    }

    private fun isAsciiAlnumChar(ch: Char): Boolean =
        ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z'

    private fun isCjkClausePausePunct(ch: Char): Boolean =
        ch == ',' || ch == '，' ||
            ch == '!' || ch == '！' || ch == '?' || ch == '？' ||
            ch == ';' || ch == '；' || ch == ':' || ch == '：'

    private fun isSingleCjkPeriodAt(s: String, idx: Int): Boolean =
        idx > 0 &&
            (s[idx] == '。' || s[idx] == '.') &&
            isCjkIdeographChar(s[idx - 1]) &&
            (idx + 1 >= s.length || (!isAsciiAlnumChar(s[idx + 1]) && s[idx + 1] != '.' && s[idx + 1] != '。'))

    internal fun canonicalizeCjkSentencePunctuationLine(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        if (s.contains("微信号") || s.contains("wechat", ignoreCase = true) || foldWechatIdLabelColonForMatch(s) != null) {
            return null
        }
        var hasCjk = false
        for (ch in s) {
            val t = Character.getType(ch)
            if (t == Character.FORMAT.toInt() || t == Character.CONTROL.toInt() || t == Character.SURROGATE.toInt()) {
                return null
            }
            if (isCjkIdeographChar(ch)) hasCjk = true
        }
        if (!hasCjk) return null
        val sb = StringBuilder(s.length)
        for (i in s.indices) {
            val ch = s[i]
            if (ch == ' ' && i > 0 && i + 1 < s.length) {
                val prevIsClausePause = isCjkClausePausePunct(s[i - 1])
                val prevIsSinglePeriod = isSingleCjkPeriodAt(s, i - 1)
                val nextIsCjk = isCjkIdeographChar(s[i + 1])
                val nextIsCjkClauseAsciiValue = isAsciiAlnumChar(s[i + 1]) &&
                    prevIsClausePause &&
                    i >= 2 &&
                    isCjkIdeographChar(s[i - 2])
                if ((prevIsClausePause || prevIsSinglePeriod) && (nextIsCjk || nextIsCjkClauseAsciiValue)) {
                    continue
                }
            }
            val mapped = when (ch) {
                '，' -> ','
                '？' -> '?'
                '！' -> '!'
                '；' -> ';'
                '：' -> ':'
                '（' -> '('
                '）' -> ')'
                '【' -> '['
                '】' -> ']'
                '“', '”', '＂' -> '"'
                '‘', '’', '＇' -> '\''
                '～' -> '~'
                '。' -> if (isSingleCjkPeriodAt(s, i)) '.' else ch
                else -> ch
            }
            sb.append(mapped)
        }
        return sb.toString()
    }

    internal fun canonicalizeSectionTimeHintForAnchor(hint: String): String {
        val trimmed = hint.trim()
        if (trimmed.isEmpty()) return ""
        return if (TIME_BAR_REGEX.matches(trimmed)) {
            canonicalizeTimeBarForCorroboration(trimmed)
        } else {
            trimmed.replace(Regex("\\s+"), " ")
        }
    }

    internal fun canonicalizeMergedBubbleTextForAnchor(rawMultiLineText: String): String {
        val trimmed = rawMultiLineText.trim()
        if (trimmed.isEmpty()) return ""
        if ('\n' !in trimmed && TIME_BAR_REGEX.matches(trimmed)) {
            return canonicalizeTimeBarForCorroboration(trimmed)
        }
        val lines = rawMultiLineText.split('\n')
        val parts = ArrayList<String>(lines.size)
        for (line in lines) {
            val canonLine = (canonicalizeCjkSentencePunctuationLine(line) ?: line)
                .replace(Regex("\\s+"), " ")
                .trim()
            if (canonLine.isNotEmpty()) {
                parts.add(canonLine)
            }
        }
        return joinWrappedParts(parts)
    }

    private fun joinWrappedParts(parts: List<String>): String {
        if (parts.isEmpty()) return ""
        val sb = StringBuilder(parts.first())
        for (i in 1 until parts.size) {
            val next = parts[i]
            val prevCh = sb.lastOrNull() ?: ' '
            val nextCh = next.first()
            val bothAsciiWord = prevCh.code < 128 && nextCh.code < 128 &&
                prevCh.isLetterOrDigit() && nextCh.isLetterOrDigit()
            if (bothAsciiWord) sb.append(' ')
            sb.append(next)
        }
        return sb.toString()
    }

    private fun isEdgeOcrNoisePunct(ch: Char): Boolean = when (ch) {
        '.', ',', '，', '。', '．', '·', '、', '?', '？', ':', '：', ';', '；',
        '|', '｜', '!', '！', '\'', '’', '‘', '"', '“', '”', '~', '～', '-', '_', '—', '–', '－',
        '【', '（', '(', '[', '〈', '〈', '〉', '《', '》', '「' -> true
        else -> false
    }

    /**
     * Strip at most 2 leading non-alphanumeric non-CJK glyph artifacts produced by
     * left crop-boundary overlap with the avatar or bubble arrow (e.g. "?你好", "．你好", "【你站着").
     * Trailing punctuation (such as "?" vs no "?") and all letters/digits/CJK are never stripped.
     */
    private fun stripEdgeOcrPunctuationNoise(s: String): String {
        var start = 0
        var end = s.length
        var strippedStart = 0
        while (start < end && strippedStart < 2 && isEdgeOcrNoisePunct(s[start])) {
            start++
            strippedStart++
        }
        return s.substring(start, end)
    }

    internal fun hasEdgeArtifactCjkCorroboration(primary: String, secondary: String): Boolean {
        val cp = canonicalizeCjkSentencePunctuationLine(primary) ?: return false
        val cs = canonicalizeCjkSentencePunctuationLine(secondary) ?: return false
        val sp = stripEdgeOcrPunctuationNoise(cp)
        val ss = stripEdgeOcrPunctuationNoise(cs)
        if (sp.isEmpty() || sp != ss) return false
        var cjkCount = 0
        for (ch in sp) {
            if (isCjkIdeographChar(ch)) cjkCount++
        }
        return cjkCount >= 3
    }

    /**
     * Meaning-identical orthographic / variant pairs (traditional-variant of the same word, never
     * homophone typos like 清/请 or 的/得). Only used when the secondary pass is very confident (>=0.96).
     */
    private val ORTHOGRAPHIC_VARIANT_PAIRS: Set<Pair<Char, Char>> = setOf(
        '着' to '著',
        '于' to '於',
        '台' to '臺',
        '里' to '裡',
        '群' to '羣',
    )

    private fun areOrthographicVariants(a: Char, b: Char): Boolean =
        (a to b) in ORTHOGRAPHIC_VARIANT_PAIRS || (b to a) in ORTHOGRAPHIC_VARIANT_PAIRS

    internal fun hasOrthographicVariantCorroboration(block: OcrLineBlock): Boolean {
        if (!block.secondaryConfidence.isFinite() || block.secondaryConfidence < 0.96f) return false
        val primary = block.text.trim()
        val secondary = block.secondaryText.trim()
        if (primary.isEmpty() || secondary.isEmpty()) return false
        val cp = canonicalizeCjkSentencePunctuationLine(primary) ?: return false
        val cs = canonicalizeCjkSentencePunctuationLine(secondary) ?: return false
        if (cp.length != cs.length || cp.length < 8) return false
        var cjkCount = 0
        var diffCount = 0
        for (i in cp.indices) {
            val a = cp[i]
            val b = cs[i]
            if (isCjkIdeographChar(a)) cjkCount++
            if (a != b) {
                if (!isCjkIdeographChar(a) || !isCjkIdeographChar(b) || !areOrthographicVariants(a, b)) {
                    return false
                }
                diffCount++
            }
        }
        return diffCount == 1 && cjkCount >= 8
    }

    internal fun hasCorroboratedTextConfidence(
        block: OcrLineBlock,
        allowWechatIdLabelColonFold: Boolean = false,
    ): Boolean {
        if (hasValidHighConfidence(block.confidence)) return true
        if (block.mlkitCropCorroborated) return true
        if (!isEligibleForSecondPass(block.confidence)) return false
        if (!hasValidHighConfidence(block.secondaryConfidence)) return false
        val primary = block.text.trim()
        val secondary = block.secondaryText.trim()
        if (primary.isEmpty() || secondary.isEmpty()) return false
        if (primary == secondary) return true
        val b = block.boundsNorm
        if (!hasBubbleContainerEvidence(block) && b.size == 4 && b[0] >= 250 && b[2] <= 750) {
            if (resolveCorroboratedTimeBarText(block) != null) return true
            if (TIME_BAR_REGEX.matches(primary) &&
                TIME_BAR_REGEX.matches(secondary) &&
                canonicalizeTimeBarForCorroboration(primary) == canonicalizeTimeBarForCorroboration(secondary)
            ) {
                return true
            }
        }
        if (!allowWechatIdLabelColonFold) {
            val canonPrimary = canonicalizeCjkSentencePunctuationLine(primary)
            val canonSecondary = canonicalizeCjkSentencePunctuationLine(secondary)
            if (canonPrimary != null && canonPrimary == canonSecondary) return true
            return hasEdgeArtifactCjkCorroboration(primary, secondary) ||
                hasOrthographicVariantCorroboration(block)
        }
        val foldedPrimary = foldWechatIdLabelColonForMatch(primary) ?: return false
        val foldedSecondary = foldWechatIdLabelColonForMatch(secondary) ?: return false
        return foldedPrimary == foldedSecondary
    }

    internal fun isHighConfidenceProfileActionBlock(block: OcrLineBlock): Boolean =
        resolveHighConfidenceLayoutText(block, PROFILE_ACTION_LANDMARKS) != null

    internal fun isSecondPassPriorityLandmark(block: OcrLineBlock): Boolean {
        val txt = block.text.trim()
        if (txt in ME_TAB_LANDMARKS || txt in HOME_TAB_SLOTS || txt in PROFILE_ACTION_LANDMARKS) {
            return true
        }
        val b = block.boundsNorm
        if (b.size != 4) return false
        if (b[0] in 75..260 && b[2] <= 520 && b[1] in 200..855) return true
        return b[1] >= 860
    }

    internal fun resolveHighConfidenceLayoutText(
        block: OcrLineBlock,
        allowedLabels: Set<String>,
    ): String? {
        if (block.recheckedMeMenuLandmark.isNotEmpty()) {
            if (block.hasBubbleContainerProof) return null
            val b = block.boundsNorm
            if (b.size != 4 || b[0] !in 80..235 || b[2] > 510 || b[1] !in 205..850) return null
            val rec = block.recheckedMeMenuLandmark
            if (rec in allowedLabels &&
                rec in ME_TAB_LANDMARKS &&
                block.secondaryText.trim() == rec &&
                hasValidHighConfidence(block.secondaryConfidence)
            ) {
                return rec
            }
            return null
        }
        if (block.hasBubbleContainerProof || block.boundsNorm.size != 4) return null
        val bx = block.boundsNorm
        val primary = block.text.trim()
        val inMenuLabelColumn = bx[0] in 0..220 && bx[2] in 175..380 && bx[1] in 205..850
        val iconPrefixed = if (inMenuLabelColumn) findIconPrefixedMeMenuLabel(primary, allowedLabels) else null
        if (hasValidHighConfidence(block.confidence)) {
            return primary.takeIf { it in allowedLabels } ?: iconPrefixed
        }
        if (iconPrefixed != null) return iconPrefixed
        if (!isEligibleForSecondPass(block.confidence)) return iconPrefixed
        if (!hasValidHighConfidence(block.secondaryConfidence)) return null
        val secondary = block.secondaryText.trim()
        return secondary.takeIf { it in allowedLabels } ?: iconPrefixed
    }

    /**
     * Left menu rows in WeChat's Me tab draw an icon immediately before the label. ML Kit can glue 1-2
     * icon stroke glyphs onto the start of the text (e.g. "6服务", "發设置"), expanding x1 to ~43 and
     * lowering confidence to ~0.5. Accept such a label only when it ends with a known landmark inside
     * the left menu label column (right edge aligned with pure label rows), never right-side promo text.
     */
    private fun findIconPrefixedMeMenuLabel(raw: String, allowedLabels: Set<String>): String? {
        val clean = raw.trim()
        if (clean.length < 2 || clean.length > 7 || clean.any { it.isWhitespace() }) return null
        return allowedLabels.firstOrNull { lm ->
            clean != lm && clean.endsWith(lm) && (clean.length - lm.length) in 1..2
        }
    }

    private fun combineConfidence(a: Float, b: Float): Float =
        if (a.isFinite() && b.isFinite() && a in 0.0f..1.0f && b in 0.0f..1.0f) {
            minOf(a, b)
        } else {
            0.0f
        }

    private val TIME_BAR_DATE_ONLY_REGEX = Regex(
        "^(?:昨天|前天|星期[一二三四五六日天]|周[一二三四五六日天]|\\d{4}年\\d{1,2}月\\d{1,2}日|\\d{1,2}月\\d{1,2}日|\\d{4}[-/]\\d{1,2}[-/]\\d{1,2})$",
    )
    private val TIME_BAR_TIME_ONLY_REGEX = Regex(
        "^(?:(?:凌晨|早上|上午|中午|下午|晚上)\\s*)?\\d{1,2}[:：]\\d{2}$",
    )
    private val TIME_BAR_REGEX = Regex(
        "^(?:(?:凌晨|早上|上午|中午|下午|晚上)\\s*)?\\d{1,2}[:：]\\d{2}$|" +
            "^(?:昨天|前天|星期[一二三四五六日天]|周[一二三四五六日天]|\\d{4}年\\d{1,2}月\\d{1,2}日|\\d{1,2}月\\d{1,2}日)(?:\\s*(?:(?:凌晨|早上|上午|中午|下午|晚上)\\s*)?\\d{1,2}[:：]\\d{2})?$|" +
            "^\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}(?:\\s+(?:(?:凌晨|早上|上午|中午|下午|晚上)\\s*)?\\d{1,2}[:：]\\d{2})?$",
    )

    internal fun tryJoinSplitCenteredTimeBar(
        aBounds: IntArray,
        aText: String,
        aHasContainer: Boolean,
        bBounds: IntArray,
        bText: String,
        bHasContainer: Boolean,
    ): Pair<String, IntArray>? {
        if (aHasContainer || bHasContainer || aBounds.size != 4 || bBounds.size != 4) return null
        val aH = (aBounds[3] - aBounds[1]).coerceAtLeast(1)
        val bH = (bBounds[3] - bBounds[1]).coerceAtLeast(1)
        val minH = minOf(aH, bH)
        val aCy = (aBounds[1] + aBounds[3]) / 2
        val bCy = (bBounds[1] + bBounds[3]) / 2
        if (abs(aCy - bCy) > 10) return null
        if (minOf(aBounds[3], bBounds[3]) - maxOf(aBounds[1], bBounds[1]) < minH / 2) return null
        val aIsLeft = aBounds[0] <= bBounds[0]
        val leftBounds = if (aIsLeft) aBounds else bBounds
        val rightBounds = if (aIsLeft) bBounds else aBounds
        val leftTxt = (if (aIsLeft) aText else bText).trim()
        val rightTxt = (if (aIsLeft) bText else aText).trim()
        if (leftTxt.isEmpty() || rightTxt.isEmpty()) return null
        val gapX = rightBounds[0] - leftBounds[2]
        if (gapX !in -4..48) return null
        if (!TIME_BAR_DATE_ONLY_REGEX.matches(leftTxt) || !TIME_BAR_TIME_ONLY_REGEX.matches(rightTxt)) {
            return null
        }
        val union = intArrayOf(
            minOf(leftBounds[0], rightBounds[0]),
            minOf(leftBounds[1], rightBounds[1]),
            maxOf(leftBounds[2], rightBounds[2]),
            maxOf(leftBounds[3], rightBounds[3]),
        )
        if (classifySide(union) != ChatBubbleSide.CENTER_SYSTEM) return null
        val joined = "$leftTxt $rightTxt"
        return if (TIME_BAR_REGEX.matches(joined)) joined to union else null
    }

    internal fun isVerifiedSplitSectionTimeGroupForMediaBypass(a: OcrLineBlock, b: OcrLineBlock): Boolean =
        hasCorroboratedTextConfidence(a) &&
            hasCorroboratedTextConfidence(b) &&
            tryJoinSplitCenteredTimeBar(
                aBounds = a.boundsNorm,
                aText = a.text,
                aHasContainer = hasBubbleContainerEvidence(a),
                bBounds = b.boundsNorm,
                bText = b.text,
                bHasContainer = hasBubbleContainerEvidence(b),
            ) != null
    private val STATUS_BAR_REGEX = Regex(
        "^(?:\\d{1,3}%|Wi-?Fi|5G|4G|HD)$",
        RegexOption.IGNORE_CASE,
    )

    private val SYSTEM_NOTICE_PREFIXES = listOf(
        "以上是打招呼的内容",
        "你已添加了",
        "你们已成为好友",
        "以下为新消息",
        "对方已收款",
        "你撤回了一条消息",
        "对方撤回了一条消息",
        "拍了拍",
        "开启了朋友验证",
    )
    private val SYSTEM_DIVIDER_NEW_MSG_REGEX = Regex("^[\\-—\\s]*以下为新消息[\\-—\\s]*$")
    private val SYSTEM_PAYMENT_RECEIVED_REGEX = Regex("^对方已收款[。！!]?$")
    private val SYSTEM_RECALLED_REGEX = Regex("^(?:你撤回了一条消息(?:\\s+重新编辑)?|对方撤回了一条消息|.{1,32}撤回了一条消息)$")
    private val SYSTEM_TICKLE_REGEX = Regex("^.{1,32}拍了拍.{1,32}$")
    private val SYSTEM_FRIEND_VERIFY_REGEX = Regex("^.{1,32}开启了朋友验证(?:[，,。].*)?$")

    private val GROUP_HEADER_EXACT = setOf("群聊", "群公告", "群成员", "未命名群聊", "发起群聊")
    private val GROUP_HEADER_SUBTITLE_REGEX = Regex("^[\\(（]\\d+[\\)）]$|^[\\(（]?\\d+人[\\)）]?$")
    private val GROUP_SYSTEM_BANNER_MARKERS = listOf(
        "加入了群聊",
        "加入群聊",
        "移出了群聊",
        "退出群聊",
        "修改群名为",
        "成为新群主",
        "开启了群聊邀请确认",
        "发起了群收款",
        "邀请你加入了群",
        "扫描二维码加入群",
        "群公告",
        "群待办",
        "群接龙",
        "群直播",
    )
    private val GROUP_STRUCTURE_MARKERS = listOf(
        "群公告",
        "群成员",
        "群待办",
        "群接龙",
        "群直播",
        "群收款",
        "选择提醒的人",
        "有人@我",
        "有人@你",
        "@所有人",
        "群聊",
    )
    private val GROUP_MENTION_PILL_TEXTS = setOf("有人@我", "[有人@我]", "有人@你", "[有人@你]")
    private val GROUP_ROLE_BADGES = setOf("群主", "管理员")
    private val ME_TAB_WXID_REGEX = Regex("^(?:微信号|WeChat\\s*ID)\\s*[:：]?\\s*([A-Za-z][A-Za-z0-9_-]{3,63})$", RegexOption.IGNORE_CASE)
    private val WECHAT_ID_LABEL_PREFIX_REGEX = Regex("^(?:微信号|WeChat\\s*ID)\\s*[:：]?\\s*(.+)$", RegexOption.IGNORE_CASE)
    private val NICKNAME_LINE_REGEX = Regex("^(?:昵称|Nickname)\\s*[:：]\\s*(.+)$", RegexOption.IGNORE_CASE)
    private val NEW_MSG_PILL_REGEX = Regex("^\\d+\\s*条新消息$")
    private val RETURN_TO_BOTTOM_PILL_REGEX = Regex("^(?:回到底部|回到最新位置|点击回到底部|查看最新消息)$")
    private val NON_TEXT_PLACEHOLDERS = setOf("[图片]", "[语音]", "[视频]", "[文件]", "[动画表情]", "[位置]", "[名片]", "[链接]")
    private val ME_TAB_LANDMARKS = setOf("服务", "支付", "收藏", "朋友圈", "卡包", "小店与卡包", "表情", "设置", "Services", "Pay", "Favorites", "Moments", "Settings")
    private val ME_TAB_EXCLUSIVE_LANDMARKS = setOf("服务", "支付", "卡包", "小店与卡包", "表情", "设置", "Services", "Pay", "Settings")
    private val HOME_TAB_SLOTS = listOf("微信", "通讯录", "发现", "我")
    private val HOME_TAB_SLOTS_SET = HOME_TAB_SLOTS.toSet()
    private val CHAT_INPUT_OCR_CHROME = setOf(
        "发送", "Send", "按住 说话", "Hold to Talk", "切换到按住说话", "切换到键盘", "更多功能按钮",
        "可按住 说话", "可按住 转文字", "按住 转文字",
    )
    private val NON_CHAT_HEADER_TITLES = setOf(
        "设置",
        "Settings",
        "服务",
        "Services",
        "支付",
        "Pay",
        "卡包",
        "表情",
        "收藏",
        "朋友圈",
        "公众号",
        "服务号",
        "订阅号",
        "订阅号消息",
        "看一看",
        "搜一搜",
        "视频号",
        "小程序",
        "聊天信息",
        "聊天详情",
        "个人资料",
        "朋友资料",
        "朋友权限",
        "设置备注和标签",
        "账号与安全",
        "我",
        "Me",
    )
    private val PROFILE_ACTION_LANDMARKS = setOf(
        "发消息",
        "音视频通话",
        "朋友权限",
        "设置备注和标签",
        "添加到通讯录",
        "更多信息",
        "Messages",
        "Audio/Video Call",
        "Friend Permissions",
        "Set Remark and Tags",
        "Add to Contacts",
    )
    private val PROFILE_SECTION_STOP_LANDMARKS = PROFILE_ACTION_LANDMARKS + setOf(
        "朋友资料",
        "朋友圈",
        "个性签名",
        "来源",
        "Moments",
    )
    private val PROFILE_NON_TITLE_LABELS = setOf(
        "返回",
        "Navigate up",
        "Back",
        "更多",
        "个人资料",
        "朋友资料",
        "朋友圈",
        "来源",
        "地区",
        "个性签名",
        "女",
        "男",
    ) + PROFILE_ACTION_LANDMARKS
    private val NON_CHAT_PAGE_MARKERS = setOf(
        "查找聊天内容",
        "消息免打扰",
        "置顶聊天",
        "清空聊天记录",
        "账号与安全",
        "最常使用",
        "聊天记录",
    )
    private val CLONE_APP_OPTION_REGEX = Regex(
        "^(?:(?:微信|WeChat)\\s*[·•\\-\\(（\\[]?\\s*(?:分身|双开|应用分身|clone|dual|multiapp)\\s*[\\)）\\]]?(?:\\s*\\d+)?|(?:分身|双开|应用分身|clone|dual|multiapp)\\s*[·•\\-\\(（]?\\s*(?:微信|WeChat)?\\s*[\\)）]?)$",
        RegexOption.IGNORE_CASE,
    )
    private val CHOOSER_EXPLICIT_PROMPTS = listOf("选择要打开的应用", "选择打开方式", "使用以下应用打开")
    private val CLONE_OCR_KEYWORDS = listOf("分身", "双开", "应用分身", "(clone)", "clone", "dual", "multiapp")
    private val SWITCH_ACCOUNT_OCR_HEADINGS = setOf("轻触头像以切换账号", "轻触头像切换账号", "切换账号", "切换微信号")
    private val SWITCH_ACCOUNT_OCR_ACTIONS = setOf("添加账号", "换个账号", "退出登录", "登录其他账号", "取消", "切换账号")
    private val LOGIN_MODE_OCR_LABELS = setOf(
        "微信号/QQ号/邮箱登录",
        "用微信号/QQ号/邮箱登录",
        "手机号登录",
        "用手机号登录",
        "登录微信",
        "微信登录",
        "使用其他方式登录",
        "其他方式登录",
        "国家/地区",
    )
    private val LOGIN_FIELD_OCR_LABELS = setOf(
        "请填写手机号",
        "请填写微信号/QQ号/邮箱",
        "请填写密码",
        "请输入密码",
        "请填写验证码",
        "手机号",
        "密码",
        "微信号/QQ号/邮箱",
        "验证码",
    )
    private val LOGIN_ACTION_OCR_LABELS = setOf("登录", "同意并登录", "下一步", "找回密码", "紧急冻结", "重新登录")

    enum class ChatBubbleSide {
        LEFT_INBOUND,
        RIGHT_SELF,
        CENTER_SYSTEM,
        AMBIGUOUS,
    }

    data class ParsedChatItem(
        val text: String,
        val side: ChatBubbleSide,
        val msgType: String,
        val sectionTimeHint: String,
        val bounds: IntArray,
        val isSystemNotice: Boolean = false,
        val confidence: Float = 1.0f,
        val hasBubbleContainerProof: Boolean = false,
        val hasCorroboratedConfidence: Boolean = hasValidHighConfidence(confidence),
        internal val canonicalAnchorText: String = "",
    ) {
        internal fun resolvedAnchorText(): String =
            canonicalAnchorText.ifEmpty { canonicalizeMergedBubbleTextForAnchor(text) }
    }

    enum class PrivateChatUncertainDetail {
        NONE,
        LOW_CONF_TIME_BAR,
        RIGHT_SELF_LOW_CONF,
        CENTERED_NOTICE_UNCERTAIN,
        BUBBLE_SIDE_AMBIGUOUS,
        LEFT_INBOUND_LOW_CONF,
        MANAGER_BOUNDARY_UNCERTAIN,
        OTHER,
    }

    data class ParsedPrivateChatScreen(
        val ok: Boolean,
        val errorCode: String = "",
        val errorReasonZh: String = "",
        val observedHeaderTitle: String = "",
        val isGroupDetected: Boolean = false,
        val items: List<ParsedChatItem> = emptyList(),
        val hasUncertainInboundBoundary: Boolean = false,
        val hasLowConfidenceInbound: Boolean = false,
        val hasUncertainNoticeOrBubble: Boolean = false,
        val uncertainDetail: PrivateChatUncertainDetail = PrivateChatUncertainDetail.NONE,
    )

    private val MEDIA_BYPASS_RISK_KEYWORDS = listOf(
        "验证码",
        "校验码",
        "动态码",
        "安全码",
        "订单",
        "付款",
        "收款",
        "转账",
        "退款",
        "微信支付",
        "密码",
        "登录",
        "切换账号",
        "切换微信号",
        "分身",
        "双开",
        "冻结",
        "风控",
        "群聊",
        "群公告",
        "撤回",
        "拍了拍",
        "朋友验证",
        "以下为新消息",
    )

    private val TRAILING_IMAGE_HINT_MEDIA_NOUNS = listOf(
        "图片",
        "原图",
        "大图",
        "照片",
        "相片",
        "图像",
        "image",
        "photo",
    )

    private val TRAILING_IMAGE_HINT_ACTION_OR_STATE_CUES = listOf(
        "提示",
        "查看",
        "打开",
        "下载",
        "加载",
        "重新",
        "清理",
        "过期",
        "失效",
        "浏览",
        "详情",
        "点击",
        "长按",
        "放大",
        "保存",
        "说明",
        "view",
        "open",
        "retry",
        "expired",
    )

    private val TRAILING_IMAGE_ADD_HINT_REGEX = Regex(
        "^[\\u4E00-\\u9FFF]图片\\s?添加[为到至][\\u4E00-\\u9FFF]{2}$"
    )

    internal fun isTrailingImageHintTextForMediaBoundary(rawText: String): Boolean {
        val clean = rawText.trim().replace(Regex("\\s+"), " ")
        if (clean.length !in 4..28) return false
        if (isRiskSignalTextForMediaBypass(clean)) return false
        if (TIME_BAR_REGEX.matches(clean) || SYSTEM_DIVIDER_NEW_MSG_REGEX.matches(clean)) return false
        if (isStructuredSystemNoticeText(clean)) return false
        val box = VisibleTextBox(text = clean, cls = "OcrLine", bounds = intArrayOf(350, 800, 650, 825))
        if (isNavigationChromeBox(box, 955) || isNewMessagePillBox(box) || clean in CHAT_INPUT_OCR_CHROME) return false
        if (clean.any { it == '？' || it == '?' || it == '！' || it == '!' }) return false
        if (TRAILING_IMAGE_ADD_HINT_REGEX.matches(clean)) return true
        val hasNoun = TRAILING_IMAGE_HINT_MEDIA_NOUNS.any { clean.contains(it, ignoreCase = true) }
        val hasCue = TRAILING_IMAGE_HINT_ACTION_OR_STATE_CUES.any { clean.contains(it, ignoreCase = true) }
        return hasNoun && hasCue
    }

    internal fun isRiskSignalTextForMediaBypass(rawText: String): Boolean {
        val clean = rawText.trim()
        if (clean.isEmpty()) return false
        return MEDIA_BYPASS_RISK_KEYWORDS.any { clean.contains(it, ignoreCase = true) }
    }

    internal enum class AvatarTextureOcrRejectKind {
        NONE,
        RISK,
        BUBBLE_EVIDENCE,
        OUTER_TOUCH,
        INNER_NO_SILHOUETTE,
        CROSS_OUT,
        LONG_TEXT,
        EDGE_OVERSIZE,
        LARGE_BOX,
        SILHOUETTE_LARGE_BOX,
        SILHOUETTE_LOW_TEXTURE,
        INTERNAL,
    }

    private const val MAX_AVATAR_TEXTURE_TOKEN_CODE_POINTS = 3

    internal fun hasBubbleContainerEvidence(blk: OcrLineBlock): Boolean =
        blk.hasBubbleContainerProof ||
            blk.bubbleId.isNotBlank() ||
            (blk.bubbleBoundsNorm != null && blk.bubbleBoundsNorm.isNotEmpty())

    private fun stripInvisibleAndWhitespaceForAvatarTextureCheck(rawText: String): String {
        val sb = StringBuilder(rawText.length)
        var i = 0
        while (i < rawText.length) {
            val cp = Character.codePointAt(rawText, i)
            val charCount = Character.charCount(cp)
            val type = Character.getType(cp)
            val isSpaceOrInvisible = Character.isWhitespace(cp) ||
                Character.isSpaceChar(cp) ||
                type == Character.FORMAT.toInt() ||
                type == Character.CONTROL.toInt() ||
                type == Character.SPACE_SEPARATOR.toInt() ||
                type == Character.LINE_SEPARATOR.toInt() ||
                type == Character.PARAGRAPH_SEPARATOR.toInt()
            if (!isSpaceOrInvisible) {
                sb.appendCodePoint(cp)
            }
            i += charCount
        }
        return sb.toString()
    }

    private fun hasAvatarTextureRiskSignal(rawText: String): Boolean {
        if (rawText.isBlank()) return false
        if (isRiskSignalTextForMediaBypass(rawText)) return true
        val collapsed = stripInvisibleAndWhitespaceForAvatarTextureCheck(rawText)
        return collapsed.isNotEmpty() && isRiskSignalTextForMediaBypass(collapsed)
    }

    private fun isValidAvatarTextureTokenText(
        rawText: String,
        requiredNonEmpty: Boolean,
    ): Boolean {
        val clean = rawText.trim()
        if (clean.isEmpty()) return !requiredNonEmpty
        var codePoints = 0
        var i = 0
        while (i < clean.length) {
            val cp = Character.codePointAt(clean, i)
            val charCount = Character.charCount(cp)
            val type = Character.getType(cp)
            if (Character.isWhitespace(cp) ||
                Character.isSpaceChar(cp) ||
                type == Character.FORMAT.toInt() ||
                type == Character.CONTROL.toInt() ||
                type == Character.SPACE_SEPARATOR.toInt() ||
                type == Character.LINE_SEPARATOR.toInt() ||
                type == Character.PARAGRAPH_SEPARATOR.toInt() ||
                type == Character.PRIVATE_USE.toInt() ||
                type == Character.SURROGATE.toInt() ||
                type == Character.UNASSIGNED.toInt()
            ) {
                return false
            }
            if (cp == '?'.code || cp == '？'.code || cp == '!'.code || cp == '！'.code ||
                cp == '。'.code || cp == '，'.code || cp == ','.code ||
                cp == '；'.code || cp == ';'.code || cp == '：'.code || cp == ':'.code
            ) {
                return false
            }
            codePoints++
            if (codePoints > MAX_AVATAR_TEXTURE_TOKEN_CODE_POINTS) {
                return false
            }
            i += charCount
        }
        return true
    }

    internal fun classifyAvatarTextureOcrCandidate(
        blk: OcrLineBlock,
        avatarNorm: IntArray,
        allowSilhouetteEdgeTouch: Boolean = false,
        allowOversizeNaturalTexture: Boolean = false,
    ): AvatarTextureOcrRejectKind {
        if (hasAvatarTextureRiskSignal(blk.text) ||
            (blk.secondaryText.isNotEmpty() && hasAvatarTextureRiskSignal(blk.secondaryText))
        ) {
            return AvatarTextureOcrRejectKind.RISK
        }
        if (avatarNorm.size != 4 || avatarNorm[2] <= avatarNorm[0] || avatarNorm[3] <= avatarNorm[1]) {
            return AvatarTextureOcrRejectKind.INTERNAL
        }
        val ob = blk.boundsNorm
        if (ob.size != 4 || ob[2] <= ob[0] || ob[3] <= ob[1]) {
            return AvatarTextureOcrRejectKind.INTERNAL
        }
        val avL = avatarNorm[0]
        val avT = avatarNorm[1]
        val avR = avatarNorm[2]
        val avB = avatarNorm[3]
        if (ob[2] <= avL || ob[0] >= avR || ob[3] <= avT || ob[1] >= avB) {
            return AvatarTextureOcrRejectKind.OUTER_TOUCH
        }
        val roundTolNorm = if (allowSilhouetteEdgeTouch) 1 else 0
        if (ob[0] < avL - roundTolNorm || ob[2] > avR + roundTolNorm ||
            ob[1] < avT - roundTolNorm || ob[3] > avB + roundTolNorm
        ) {
            return AvatarTextureOcrRejectKind.CROSS_OUT
        }
        if (hasBubbleContainerEvidence(blk)) {
            return AvatarTextureOcrRejectKind.BUBBLE_EVIDENCE
        }
        if (!isValidAvatarTextureTokenText(blk.text, requiredNonEmpty = true)) {
            return AvatarTextureOcrRejectKind.LONG_TEXT
        }
        if (blk.secondaryText.isNotEmpty() &&
            !isValidAvatarTextureTokenText(blk.secondaryText, requiredNonEmpty = false)
        ) {
            return AvatarTextureOcrRejectKind.LONG_TEXT
        }
        val avW = (avR - avL).coerceAtLeast(1)
        val avH = (avB - avT).coerceAtLeast(1)
        val minInsetX = maxOf(3, avW / 25)
        val minInsetY = maxOf(2, avH / 25)
        val touchesInnerOrRoundingEdge =
            ob[0] < avL + minInsetX || ob[2] > avR - minInsetX ||
                ob[1] < avT + minInsetY || ob[3] > avB - minInsetY
        val obW = ob[2] - ob[0]
        val obH = ob[3] - ob[1]
        val isOversize = obW * 100 > avW * 62 ||
            obH * 100 > avH * 45 ||
            (obW * obH) * 100 > (avW * avH) * 25
        if (isOversize) {
            // Oversize avatar OCR boxes MUST stay strictly within avatar norm bounds (no 1-norm rounding protrusion).
            if (ob[0] < avL || ob[2] > avR || ob[1] < avT || ob[3] > avB) {
                return AvatarTextureOcrRejectKind.CROSS_OUT
            }
            // Oversize natural-texture bypass is strictly limited to boxes covering nearly the full avatar on both axes.
            val isNearFullAvatar = obW * 100 >= avW * 80 && obH * 100 >= avH * 80
            if (allowOversizeNaturalTexture && isNearFullAvatar) {
                return AvatarTextureOcrRejectKind.NONE
            }
            return when {
                allowSilhouetteEdgeTouch -> AvatarTextureOcrRejectKind.SILHOUETTE_LARGE_BOX
                touchesInnerOrRoundingEdge -> AvatarTextureOcrRejectKind.EDGE_OVERSIZE
                else -> AvatarTextureOcrRejectKind.LARGE_BOX
            }
        }
        if (touchesInnerOrRoundingEdge && !allowSilhouetteEdgeTouch) {
            return AvatarTextureOcrRejectKind.INNER_NO_SILHOUETTE
        }
        return AvatarTextureOcrRejectKind.NONE
    }

    internal fun isChatInputChromeBlockForSampling(
        b: OcrLineBlock,
        measuredInputBarTopNorm: Int? = resolveMeasuredInputBarTopNorm(listOf(b)),
    ): Boolean = isCredibleBottomInputBarOcrChrome(b, measuredInputBarTopNorm)

    internal fun resolveMeasuredInputBarTopNorm(blocks: List<OcrLineBlock>): Int? {
        val rawMeasured = blocks.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
            ?.takeIf { it.hasInputBarStructure && it.inputBarTopPx > 0 && it.frameHeightPx > 0 }
            ?.let { ((it.inputBarTopPx * 1000) / it.frameHeightPx).coerceIn(780, 975) }
            ?: return null
        // A bottom white message bubble has the same fill color as the input box and can be merged
        // into the pixel-detected toolbar band. When an OCR input chrome label (e.g. "可按住 转文字")
        // is clearly present far below the measured top (gap >= 50 permille), trust the OCR chrome anchor.
        val holdChromeCompact = setOf("可按住说话", "可按住转文字", "按住转文字", "按住说话")
        val chromeTop = blocks
            .filter { b ->
                b.boundsNorm.size == 4 && b.boundsNorm[1] >= 840 &&
                    !b.hasBubbleContainerProof &&
                    (b.text.trim().replace(" ", "") in holdChromeCompact ||
                        b.secondaryText.trim().replace(" ", "") in holdChromeCompact)
            }
            .minOfOrNull { it.boundsNorm[1] }
        return if (chromeTop != null && chromeTop - rawMeasured >= 50) {
            (chromeTop - 20).coerceIn(780, 975)
        } else {
            rawMeasured
        }
    }

    internal fun findOcrInputTopNormFromBlocks(
        blocks: List<OcrLineBlock>,
        measuredInputBarTopNorm: Int? = resolveMeasuredInputBarTopNorm(blocks),
    ): Int? = blocks
        .filter { isCredibleBottomInputBarOcrChrome(it, measuredInputBarTopNorm) }
        .minOfOrNull { it.boundsNorm[1] }

    internal fun computeCredibleMaxMessageBottomNorm(
        measuredInputBarTopNorm: Int?,
        ocrInputTopY: Int?,
    ): Int = if (measuredInputBarTopNorm != null) {
        minOf(955, measuredInputBarTopNorm - 6)
    } else {
        // Without a pixel measurement, fall back to 862 only when no OCR input-bar anchor is found.
        // On tall full-screen devices the input bar sits near 940 permille and bottom bubbles reach ~890.
        if (ocrInputTopY != null) minOf(950, ocrInputTopY - 8) else 862
    }

    internal fun isNonMessageChromeForSampling(
        blk: OcrLineBlock,
        maxBubbleY: Int,
        measuredInputBarTopNorm: Int? = resolveMeasuredInputBarTopNorm(listOf(blk)),
    ): Boolean {
        val box = VisibleTextBox(
            text = blk.text.trim(),
            cls = "OcrLine",
            bounds = blk.boundsNorm,
            confidence = blk.confidence,
            bubbleId = blk.bubbleId,
            bubbleBoundsNorm = blk.bubbleBoundsNorm,
            hasBubbleContainerProof = blk.hasBubbleContainerProof,
        )
        return isNavigationChromeBox(box, maxBubbleY) ||
            isNewMessagePillBox(box) ||
            isInputChromeAnchorBox(box, measuredInputBarTopNorm)
    }

    internal fun isVerifiedSectionTimeTextForMediaBypass(b: OcrLineBlock): Boolean =
        hasCorroboratedTextConfidence(b) && TIME_BAR_REGEX.matches(b.text.trim())

    internal fun isTimeBarTextForSampling(rawText: String): Boolean =
        TIME_BAR_REGEX.matches(rawText.trim())

    internal fun sha256TextForMediaBoundary(rawText: String): String {
        val clean = rawText.trim().replace(Regex("\\s+"), " ")
        val digest = MessageDigest.getInstance("SHA-256").digest(clean.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    internal fun sha256CompactTextForMediaBoundary(rawText: String): String =
        sha256TextForMediaBoundary(stripInvisibleAndWhitespaceForAvatarTextureCheck(rawText))

    private fun orderedCommonSubsequenceLength(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        val dp = IntArray(b.length + 1)
        for (i in a.indices) {
            var prevDiag = 0
            val ca = a[i]
            for (j in b.indices) {
                val temp = dp[j + 1]
                dp[j + 1] = if (ca == b[j]) {
                    prevDiag + 1
                } else {
                    maxOf(dp[j + 1], dp[j])
                }
                prevDiag = temp
            }
        }
        return dp[b.length]
    }

    private fun hasDisallowedTrailingHintPrimaryPunctuation(rawText: String): Boolean =
        rawText.any { ch ->
            ch == '?' || ch == '？' || ch == '!' || ch == '！' ||
                ch == ':' || ch == '：' || ch == '[' || ch == ']' ||
                ch == '【' || ch == '】' || ch == '"' || ch == '“' || ch == '”'
        }

    internal fun resolveCorroboratedTrailingImageHintText(
        blk: OcrLineBlock,
        exactRowProbe: LocalScreenOcrCapture.SecondaryLineResult? = null,
    ): String? {
        if (isRiskSignalTextForMediaBypass(blk.text)) return null
        if (blk.secondaryText.isNotEmpty() && isRiskSignalTextForMediaBypass(blk.secondaryText)) return null
        if (exactRowProbe != null && exactRowProbe.text.isNotEmpty() && isRiskSignalTextForMediaBypass(exactRowProbe.text)) {
            return null
        }
        if (hasCorroboratedTextConfidence(blk)) {
            return blk.text.trim()
        }
        if (!isEligibleForSecondPass(blk.confidence)) {
            return null
        }
        val pCompact = stripInvisibleAndWhitespaceForAvatarTextureCheck(blk.text)
        val candidates = ArrayList<Pair<String, Float>>(2)
        if (hasValidHighConfidence(blk.secondaryConfidence) && blk.secondaryText.isNotBlank()) {
            candidates.add(blk.secondaryText.trim() to blk.secondaryConfidence)
        }
        if (exactRowProbe != null && hasValidHighConfidence(exactRowProbe.confidence) && exactRowProbe.text.isNotBlank()) {
            candidates.add(exactRowProbe.text.trim() to exactRowProbe.confidence)
        }
        for ((secText, secConf) in candidates) {
            if ('\n' in secText || '\r' in secText) continue
            if (isRiskSignalTextForMediaBypass(secText)) return null
            val sCompact = stripInvisibleAndWhitespaceForAvatarTextureCheck(secText)
            if (sCompact.isEmpty()) continue
            if (pCompact.isNotEmpty() && pCompact == sCompact) {
                return secText
            }
            if (secConf >= 0.85f &&
                isTrailingImageHintTextForMediaBoundary(secText) &&
                pCompact.length in 2..28 &&
                !hasDisallowedTrailingHintPrimaryPunctuation(blk.text)
            ) {
                val minOverlap = maxOf(3, (sCompact.length + 1) / 2)
                if (orderedCommonSubsequenceLength(pCompact, sCompact) >= minOverlap) {
                    return secText
                }
            }
        }
        return null
    }

    internal fun looksLikeChatScreenForMediaSampling(blocks: List<OcrLineBlock>): Boolean {
        if (blocks.isEmpty()) return false
        if (detectOcrContextBlock(blocks) != null) return false
        if (detectNonPrivateChatOcrReason(blocks, requiredTargetName = null) != null) return false
        val headerCandidates = blocks.filter { b ->
            if (b.boundsNorm.size != 4) return@filter false
            val t = b.text.trim()
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            val cx = (b.boundsNorm[0] + b.boundsNorm[2]) / 2
            t.isNotEmpty() && cy in 25..148 && cx in 100..875 &&
                !isTopLeftBackUnreadBadge(t, cx) &&
                t !in NON_HEADER_LABELS &&
                !TIME_BAR_REGEX.matches(t) &&
                !STATUS_BAR_REGEX.matches(t)
        }
        if (headerCandidates.isEmpty()) return false
        if (headerCandidates.any { isGroupHeaderTitle(it.text) || GROUP_HEADER_SUBTITLE_REGEX.matches(it.text.trim()) }) {
            return false
        }
        return true
    }

    // Strict chat-input control detector reserved for Me-tab / non-chat identity screen rejection.
    // Must stay separated from private chat bottom-bar boundary anchors so chat controls mixed onto
    // the Me page (e.g. "输入消息" at y=817/830) always reject identity verification.
    private fun isChatInputIndicatorForIdentity(b: OcrLineBlock): Boolean {
        if (b.boundsNorm.size != 4 || b.boundsNorm[1] < 520) return false
        val inputExactTokens = setOf(
            "按住 说话", "Hold to Talk", "切换到按住说话", "切换到键盘", "更多功能按钮", "输入消息",
            "可按住 说话", "可按住 转文字", "按住 转文字",
        )
        val sendExactTokens = setOf("发送", "Send")
        fun matchesInputToken(text: String): Boolean {
            if (text in inputExactTokens) return true
            if (text in sendExactTokens) {
                return b.boundsNorm[1] >= 850 || b.boundsNorm[0] >= 700
            }
            return false
        }
        if (matchesInputToken(b.text.trim())) return true
        return hasValidHighConfidence(b.secondaryConfidence) && matchesInputToken(b.secondaryText.trim())
    }

    private fun isCredibleBottomInputBarOcrChrome(
        b: OcrLineBlock,
        measuredInputBarTopNorm: Int? = null,
    ): Boolean {
        if (b.boundsNorm.size != 4) return false
        return isInputChromeAnchorBox(
            box = VisibleTextBox(
                text = b.text.trim(),
                cls = "OcrLine",
                bounds = b.boundsNorm,
                confidence = b.confidence,
                bubbleId = b.bubbleId,
                bubbleBoundsNorm = b.bubbleBoundsNorm,
                hasBubbleContainerProof = b.hasBubbleContainerProof,
            ),
            measuredInputBarTopNorm = measuredInputBarTopNorm,
        )
    }

    internal enum class MeTabLayoutFailureDetail {
        OK,
        ID_LABEL_MISSING,
        MENU_ROWS_INSUFFICIENT,
        BOTTOM_TABS_MISSING,
        MENU_ALIGNMENT_INVALID,
    }

    internal enum class OcrSecondPassDiagState {
        NOT_RUN,
        NOT_NEEDED,
        COMPLETED,
        LINE_BUDGET_CAP,
        TIMEOUT_INIT,
        TIMEOUT_INFERENCE,
        PARTIAL_TIMEOUT_INFERENCE,
        SKIPPED_IN_FLIGHT,
        VERIFIER_UNAVAILABLE,
        CANCELLED,
    }

    internal enum class MeMenuRegionRecheckState {
        NOT_RUN,
        HIT,
        MISSING_CANDIDATES,
        INVALID_POSITION,
        LOW_CONFIDENCE,
        ALREADY_COMPLETE,
        SKIPPED_BUDGET,
        ABORTED_TIMEOUT,
        SKIPPED_PROFILE_CONTEXT,
        SKIPPED_NON_ME_CONTEXT,
        SKIPPED_ID_CONFLICT,
        SKIPPED_ID_LABEL_MISSING,
        SKIPPED_ID_LOW_CONF,
        ABORTED_NON_ME_PROBE,
    }

    internal enum class MeNonMeContextSource {
        NONE,
        CONTEXT_BLOCK,
        CHAT_CONTEXT,
        REAL_BUBBLE,
        PRIMARY_NON_ME_MARKER,
        SECONDARY_NON_ME_MARKER,
        LANDMARKS_INSUFFICIENT,
        RIGHT_CARD_SAMPLING_INSUFFICIENT,
        RIGHT_SUSPECTED_BUBBLE,
        NO_PIXELS,
    }

    internal data class MeMenuSkipDecision(
        val state: MeMenuRegionRecheckState,
        val nonMeSource: MeNonMeContextSource = MeNonMeContextSource.NONE,
    )

    private enum class RightSideMeCardPixelCheck {
        UNIFORM_CARD,
        SAMPLING_INSUFFICIENT,
        SUSPECTED_BUBBLE,
    }

    private data class MeMenuLayoutAnalysis(
        val rows: Set<OcrLineBlock>,
        val detail: MeTabLayoutFailureDetail,
    )

    internal fun resolveSecondPassDiagState(blocks: List<OcrLineBlock>): OcrSecondPassDiagState {
        val raw = blocks.firstOrNull { it.secondPassDiagState.isNotEmpty() }?.secondPassDiagState.orEmpty()
        return OcrSecondPassDiagState.entries.firstOrNull { it.name == raw }
            ?: OcrSecondPassDiagState.NOT_RUN
    }

    internal fun resolveMenuRegionRecheckState(
        blocks: List<OcrLineBlock>,
        debugBuild: Boolean = com.touchlink.android.BuildConfig.DEBUG,
    ): MeMenuRegionRecheckState {
        if (!debugBuild) return MeMenuRegionRecheckState.NOT_RUN
        val raw = blocks.firstOrNull { it.menuRegionRecheckState.isNotEmpty() }?.menuRegionRecheckState.orEmpty()
        return MeMenuRegionRecheckState.entries.firstOrNull { it.name == raw }
            ?: MeMenuRegionRecheckState.NOT_RUN
    }

    internal fun resolveMenuNonMeContextSource(
        blocks: List<OcrLineBlock>,
        debugBuild: Boolean = com.touchlink.android.BuildConfig.DEBUG,
    ): MeNonMeContextSource {
        if (!debugBuild) return MeNonMeContextSource.NONE
        if (resolveMenuRegionRecheckState(blocks, debugBuild = true) != MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT) {
            return MeNonMeContextSource.NONE
        }
        val raw = blocks.firstOrNull { it.menuNonMeContextSource.isNotEmpty() }?.menuNonMeContextSource.orEmpty()
        return MeNonMeContextSource.entries.firstOrNull { it.name == raw }
            ?: MeNonMeContextSource.NONE
    }

    // This only selects frames for a second background sample. Account identity
    // still requires a high-confidence exact match in verifyMeTabFromOcr.
    private fun analyzeMeMenuRows(blocks: List<OcrLineBlock>): MeMenuLayoutAnalysis {
        val lines = blocks.filter { it.boundsNorm.size == 4 && !it.hasBubbleContainerProof }
        val hasLabel = lines.any {
            it.boundsNorm[1] < 300 && (WECHAT_ID_LABEL_PREFIX_REGEX.matches(it.text.trim()) ||
                WECHAT_ID_LABEL_ONLY_REGEX.matches(it.text.trim()))
        }
        if (!hasLabel) return MeMenuLayoutAnalysis(emptySet(), MeTabLayoutFailureDetail.ID_LABEL_MISSING)
        val rows = lines.mapNotNull { line ->
            val b = line.boundsNorm
            if (b[0] !in 20..235 || b[2] !in 175..510 || b[1] !in 205..850) return@mapNotNull null
            resolveHighConfidenceLayoutText(line, ME_TAB_LANDMARKS)?.let { it to line }
        }.distinctBy { it.first }.sortedBy { it.second.boundsNorm[1] }
        val exclusive = rows.count { it.first in ME_TAB_EXCLUSIVE_LANDMARKS }
        if (rows.size < 2 || exclusive == 0) {
            return MeMenuLayoutAnalysis(emptySet(), MeTabLayoutFailureDetail.MENU_ROWS_INSUFFICIENT)
        }
        val tabs = lines.mapNotNull { line ->
            val b = line.boundsNorm
            val resolvedTab = resolveHighConfidenceLayoutText(line, HOME_TAB_SLOTS_SET) ?: return@mapNotNull null
            val slot = HOME_TAB_SLOTS.indexOf(resolvedTab)
            if (slot >= 0 && b[1] >= 860 && abs((b[0] + b[2]) / 2 - (125 + slot * 250)) <= 95) slot else null
        }.toSet()
        // Some captures clip the bottom labels. In their absence require a
        // column of four distinct, separated menu items with two exclusive labels.
        if (tabs.size < 2) {
            if (rows.size < 4 || exclusive < 2) {
                return MeMenuLayoutAnalysis(emptySet(), MeTabLayoutFailureDetail.BOTTOM_TABS_MISSING)
            }
            val bounds = rows.map { it.second.boundsNorm }
            if (bounds.maxOf { it[0] } - bounds.minOf { it[0] } > 45 ||
                bounds.zipWithNext().any { (a, b) -> b[1] - a[1] < 35 }
            ) {
                return MeMenuLayoutAnalysis(emptySet(), MeTabLayoutFailureDetail.MENU_ALIGNMENT_INVALID)
            }
        }
        return MeMenuLayoutAnalysis(rows.map { it.second }.toSet(), MeTabLayoutFailureDetail.OK)
    }

    internal fun meMenuRows(blocks: List<OcrLineBlock>): Set<OcrLineBlock> =
        analyzeMeMenuRows(blocks).rows

    internal fun canPreservePartialMeTabOnTimeout(blocks: List<OcrLineBlock>): Boolean {
        if (blocks.isEmpty()) return false
        if (detectOcrContextBlock(blocks) != null) return false
        if (hasChatContextOcr(blocks)) return false
        if (blocks.any {
                val t = it.text.trim()
                val st = it.secondaryText.trim()
                t in PROFILE_ACTION_LANDMARKS || (hasValidHighConfidence(it.secondaryConfidence) && st in PROFILE_ACTION_LANDMARKS) ||
                    t in NON_CHAT_PAGE_MARKERS || (hasValidHighConfidence(it.secondaryConfidence) && st in NON_CHAT_PAGE_MARKERS)
            }
        ) {
            return false
        }
        if (analyzeMeMenuRows(blocks).detail != MeTabLayoutFailureDetail.OK) return false

        val observed = collectObservedMeWechatIds(blocks)
        if (observed.hasConflict) return false
        if (observed.corroboratedIds.size == 1) return true

        // Allow preserving a single spurious-stroke ID row when secondary read already corroborated it,
        // so recheckMeId can perform the final single-row crop check after timeout return.
        val upper = blocks.filter { it.boundsNorm.size != 4 || it.boundsNorm[1] <= 560 }
        val strokeRow = upper.singleOrNull { hasSpuriousIdStroke(it) } ?: return false
        val id = meAccount(strokeRow.text.trim().removePrefix("|")) ?: return false
        return observed.allLabeledFullIds == setOf(id) &&
            hasValidHighConfidence(strokeRow.secondaryConfidence) &&
            meAccount(strokeRow.secondaryText) == id
    }

    // A weak or misplaced known menu label must not be treated as a new row.
    internal fun canResampleMeRow(line: OcrLineBlock, menuRows: Set<OcrLineBlock>): Boolean =
        line in menuRows || line.text.trim() !in ME_TAB_LANDMARKS

    private fun hasChatContextOcr(blocks: List<OcrLineBlock>): Boolean {
        if (blocks.any { it.hasBubbleContainerProof }) return true
        if (blocks.any { isChatInputIndicatorForIdentity(it) }) return true
        return blocks.any {
            it.boundsNorm.size == 4 && it.boundsNorm[1] <= 160 && it.boundsNorm[0] >= 750 &&
                (it.text.trim() == "聊天信息" || (hasValidHighConfidence(it.secondaryConfidence) && it.secondaryText.trim() == "聊天信息"))
        }
    }

    fun detectOcrContextBlock(blocks: List<OcrLineBlock>): Pair<String, String>? {
        if (blocks.isEmpty()) return null
        val hasChatInputChrome = hasChatContextOcr(blocks)
        val hasMeExclusive = blocks.any { it.text.trim() in ME_TAB_EXCLUSIVE_LANDMARKS }
        var hasExplicitPrompt = false
        var hasChooserPromptWithWeChatContext = false
        var primaryAppIdx = -1
        var cloneAppIdx = -1
        var hasSwitchHeading = false
        var hasCurrentUseBadge = false
        var hasSwitchAction = false
        var loginModeHits = 0
        var hasLoginField = false
        var hasLoginButton = false
        for ((idx, b) in blocks.withIndex()) {
            val txt = b.text.trim()
            if (txt.isEmpty()) continue
            if (!hasChatInputChrome) {
                if (txt in SWITCH_ACCOUNT_OCR_HEADINGS) {
                    hasSwitchHeading = true
                }
                if (txt == "当前使用") {
                    hasCurrentUseBadge = true
                }
                if (txt in SWITCH_ACCOUNT_OCR_ACTIONS) {
                    hasSwitchAction = true
                }
                if (txt in LOGIN_MODE_OCR_LABELS) {
                    loginModeHits++
                }
                if (txt in LOGIN_FIELD_OCR_LABELS || txt.startsWith("国家/地区")) {
                    hasLoginField = true
                }
                if (txt in LOGIN_ACTION_OCR_LABELS && (b.boundsNorm.size != 4 || b.boundsNorm[1] >= 350)) {
                    hasLoginButton = true
                }
            }
            if (CHOOSER_EXPLICIT_PROMPTS.any { txt.contains(it) }) {
                hasExplicitPrompt = true
            } else if (txt.contains("选择要打开") && (!hasChatInputChrome && !hasMeExclusive)) {
                hasChooserPromptWithWeChatContext = true
            }
            if (primaryAppIdx < 0 && (txt.equals("微信", ignoreCase = true) || txt.equals("WeChat", ignoreCase = true))) {
                primaryAppIdx = idx
            }
            if (cloneAppIdx < 0 && CLONE_APP_OPTION_REGEX.matches(txt)) {
                cloneAppIdx = idx
            }
        }
        val isSwitchUi = (hasSwitchHeading && (hasCurrentUseBadge || hasSwitchAction)) ||
            (hasCurrentUseBadge && hasSwitchAction)
        val isLoginUi = (loginModeHits >= 1 && (hasLoginField || hasLoginButton || loginModeHits >= 2)) ||
            (hasLoginField && hasLoginButton)
        if (isSwitchUi || isLoginUi) {
            return "IN_APP_ACCOUNT_SWITCH_UI" to "本机识字检测到微信切号或登录界面，已清除历史核验并阻断"
        }
        if (hasExplicitPrompt) {
            return "DUAL_APP_CHOOSER_ACTIVE" to "本机识字检测到系统双开选择弹窗，已禁止读取"
        }
        if (hasChooserPromptWithWeChatContext && (primaryAppIdx >= 0 || cloneAppIdx >= 0)) {
            return "DUAL_APP_CHOOSER_ACTIVE" to "本机识字检测到系统双开选择弹窗，已禁止读取"
        }
        if (!hasChatInputChrome && !hasMeExclusive && primaryAppIdx >= 0 && cloneAppIdx >= 0 && primaryAppIdx != cloneAppIdx) {
            return "DUAL_APP_CHOOSER_ACTIVE" to "本机识字检测到系统分身选择界面，已禁止读取分身或未核验槽位"
        }
        return null
    }

    internal val SINGLE_CHAT_INFO_LANDMARKS = setOf(
        "聊天信息",
        "查找聊天内容",
        "消息免打扰",
        "置顶聊天",
        "设置当前聊天背景",
        "清空聊天记录",
        "投诉",
    )

    internal enum class MeTabFailureCause {
        PROFILE_ACTION,
        CHAT_INPUT,
        MENU_BUBBLE,
        BUBBLE_ON_ME_LAYOUT,
        BUBBLE_INCOMPLETE_LAYOUT,
        BUBBLE,
        CHAT_HEADER,
        RIGHT_SELF_BUBBLE,
        OCR_TEXT_EMPTY,
        LOW_CONFIDENCE,
        MISSING_LANDMARKS,
        ID_OR_RECHECK,
        IN_APP_ACCOUNT_SWITCHED,
        IN_APP_ACCOUNT_SWITCH_UI,
        DUAL_APP_CHOOSER_ACTIVE,
        WECHAT_ACCOUNT_MISMATCH,
        DIAGNOSTIC_ERROR,
    }

    internal enum class MeTabBubbleZone {
        NONE,
        UPPER_ACCOUNT_ROW,
        MENU_ROW,
        OTHER,
        UPPER_AND_MENU,
        UPPER_AND_OTHER,
        MENU_AND_OTHER,
        ALL_ZONES,
    }

    internal enum class MeTabBubbleCategory {
        NONE,
        MENU_LANDMARK_MISCLASS,
        UPPER_ACCOUNT_ROW_MISCLASS,
        MENU_ROW_NON_LANDMARK,
        CHAT_BUBBLE_SUSPECTED,
        MIXED,
    }

    internal enum class MeTabLandmarkState {
        OK,
        LOW_CONFIDENCE,
        MISSING,
    }

    internal enum class MeTabRecheckState {
        OK,
        ID_NOT_FOUND,
        ID_LOW_CONFIDENCE,
        ID_SPLIT_OR_STROKE_UNCLEAR,
        ID_INVALID_SCORE,
        ID_INCOMPLETE_LAYOUT,
        ID_SECOND_UNCLEAR,
        ID_SECOND_LABEL,
        ID_DISAGREEMENT,
        ID_CROP_UNCLEAR,
        ID_MISMATCH,
        MENU_UNCLEAR,
    }

    internal enum class PrivateChatFailureDetail {
        NO_OCR_TEXT,
        BUBBLE_BOUNDARY_UNCERTAIN,
        NO_HEADER_TEXT,
        GROUP_CHAT_SIGNALS,
        TITLE_MISMATCH,
        PAIRING_CODE_MISMATCH,
        WINDOW_ID_CHANGED_FROM_CHAT,
        HEADER_OR_BUBBLE_LOW_CONFIDENCE,
        HOME_BOTTOM_TABS,
        PROFILE_ACTION,
        NON_CHAT_MARKERS,
        ME_TAB_LANDMARKS,
        ME_OR_PROFILE_WXID_HEADER,
        NON_CHAT_SCREEN,
        NO_MESSAGE_ITEMS,
        SIDE_AMBIGUOUS_ONLY,
        SYSTEM_OR_TIME_ONLY,
        MESSAGE_LOW_CONFIDENCE,
        MESSAGE_TOO_SHORT_OR_EMPTY,
        RETURN_NO_QUALIFYING_ANCHORS,
        RETURN_ZERO_OVERLAP,
        RETURN_GENERIC_ONLY_OVERLAP,
        RETURN_WEAK_DISTINCTIVE_OVERLAP,
        CONTEXT_BLOCKED,
        PRIVATE_CHAT_CHECK_FAILED,
        DIAGNOSTIC_ERROR,
    }

    internal enum class ChatInfoFailureDetail {
        NO_OCR_TEXT,
        GROUP_INFO_MARKERS,
        NO_HIGH_CONF_TEXT,
        HOME_BOTTOM_TABS,
        WINDOW_ID_NOT_ADVANCED,
        WINDOW_ID_MISMATCH,
        PROFILE_MARKERS_ON_INFO,
        INFO_LANDMARKS_LOW_CONFIDENCE,
        INFO_LANDMARKS_MISSING,
        CHAT_INFO_CHECK_FAILED,
        DIAGNOSTIC_ERROR,
    }

    internal enum class ContactProfileFailureDetail {
        NO_OCR_TEXT,
        WINDOW_ID_NOT_ADVANCED,
        WXID_MISMATCH,
        WXID_CONFLICTS_WITH_PAIRING,
        PROFILE_CHAT_TITLE_MISMATCH,
        PROFILE_TARGET_TITLE_MISMATCH,
        WXID_MATCHES_SELF_PRIMARY,
        WXID_LABEL_MISSING,
        WXID_FORMAT_OR_SPLIT_INVALID,
        WXID_VALUE_MISSING,
        PROFILE_TITLE_MISSING,
        STILL_ON_ME_TAB,
        CHAT_OR_BUBBLE_PRESENT,
        PROFILE_LANDMARKS_MISSING,
        PROFILE_LANDMARK_LOW_CONFIDENCE,
        WXID_LOW_CONFIDENCE,
        PROFILE_TITLE_LOW_CONFIDENCE,
        CONTEXT_BLOCKED,
        PROFILE_CHECK_FAILED,
        DIAGNOSTIC_ERROR,
    }

    internal enum class ProfileTitleRecheckState {
        NOT_ATTEMPTED,
        CONFIRMED,
        RECHECK_FAILED,
        TITLE_CONFLICT,
    }

    // Diagnostic categories only. Never emit sampled text, wxid, nickname, hash, coordinates or exact counts.
    internal fun meTabRejectionCode(blocks: List<OcrLineBlock>): String = when {
        blocks.any {
            (resolveHighConfidenceLayoutText(it, PROFILE_ACTION_LANDMARKS) ?: it.text.trim()) in PROFILE_ACTION_LANDMARKS
        } -> "PROFILE_ACTION"
        blocks.any { isChatInputIndicatorForIdentity(it) } -> "CHAT_INPUT"
        blocks.any { it.hasBubbleContainerProof && it.text.trim() in ME_TAB_LANDMARKS } -> "MENU_BUBBLE"
        blocks.any { it.hasBubbleContainerProof } -> when {
            meMenuRows(blocks).isNotEmpty() -> "BUBBLE_ON_ME_LAYOUT"
            blocks.any { it.text.trim() in ME_TAB_LANDMARKS } -> "BUBBLE_INCOMPLETE_LAYOUT"
            else -> "BUBBLE"
        }
        hasChatContextOcr(blocks) -> "CHAT_HEADER"
        else -> "MISSING_LANDMARKS"
    }

    internal fun diagnoseMeTabFailure(
        blocks: List<OcrLineBlock>,
        errorCode: String,
        expectedWechatId: String = "",
        debugBuild: Boolean = com.touchlink.android.BuildConfig.DEBUG,
    ): String = runCatching {
        val cleanErr = errorCode.trim()
        val hasMeTabLandmarks = blocks.any {
            resolveHighConfidenceLayoutText(it, ME_TAB_EXCLUSIVE_LANDMARKS) != null
        } || blocks.count {
            resolveHighConfidenceLayoutText(it, ME_TAB_LANDMARKS) != null
        } >= 2
        val hasLowConfMeTabLandmarks = !hasMeTabLandmarks && (
            blocks.any { it.text.trim() in ME_TAB_EXCLUSIVE_LANDMARKS || it.secondaryText.trim() in ME_TAB_EXCLUSIVE_LANDMARKS } ||
                blocks.count { it.text.trim() in ME_TAB_LANDMARKS || it.secondaryText.trim() in ME_TAB_LANDMARKS } >= 2
            )
        val landmarkState = when {
            hasMeTabLandmarks -> MeTabLandmarkState.OK
            hasLowConfMeTabLandmarks -> MeTabLandmarkState.LOW_CONFIDENCE
            else -> MeTabLandmarkState.MISSING
        }

        val menuAnalysis = analyzeMeMenuRows(blocks)
        val menuRows = menuAnalysis.rows
        val bubbleBlocks = blocks.filter { it.hasBubbleContainerProof }
        val zoneSet = LinkedHashSet<MeTabBubbleZone>()
        val categorySet = LinkedHashSet<MeTabBubbleCategory>()
        for (b in bubbleBlocks) {
            val txt = b.text.trim()
            val sec = b.secondaryText.trim()
            val isMenuLandmark = txt in ME_TAB_LANDMARKS || sec in ME_TAB_LANDMARKS
            val isInMenuRows = b in menuRows
            val inMenuBand = b.boundsNorm.size == 4 && b.boundsNorm[1] >= 205 && b.boundsNorm[3] <= 859 &&
                (isInMenuRows || isMenuLandmark || (menuRows.isNotEmpty() && b.boundsNorm[0] <= 510))
            val isUpperAccount = b.boundsNorm.size == 4 && (
                (b.boundsNorm[1] < 360 && !isMenuLandmark && !isInMenuRows) ||
                    (
                        b.boundsNorm[1] <= 560 && (
                            ME_TAB_WXID_REGEX.containsMatchIn(txt) ||
                                WECHAT_ID_LABEL_PREFIX_REGEX.matches(txt) ||
                                WECHAT_ID_LABEL_ONLY_REGEX.matches(txt) ||
                                txt == "个人状态" ||
                                txt == "状态"
                            )
                        )
                )
            val zone = when {
                isMenuLandmark || isInMenuRows || inMenuBand -> MeTabBubbleZone.MENU_ROW
                isUpperAccount -> MeTabBubbleZone.UPPER_ACCOUNT_ROW
                else -> MeTabBubbleZone.OTHER
            }
            zoneSet.add(zone)
            val cat = when {
                isMenuLandmark -> MeTabBubbleCategory.MENU_LANDMARK_MISCLASS
                zone == MeTabBubbleZone.UPPER_ACCOUNT_ROW -> MeTabBubbleCategory.UPPER_ACCOUNT_ROW_MISCLASS
                zone == MeTabBubbleZone.MENU_ROW -> MeTabBubbleCategory.MENU_ROW_NON_LANDMARK
                else -> MeTabBubbleCategory.CHAT_BUBBLE_SUSPECTED
            }
            categorySet.add(cat)
        }
        val bubbleZone = when {
            zoneSet.isEmpty() -> MeTabBubbleZone.NONE
            zoneSet.size == 1 -> zoneSet.first()
            zoneSet == setOf(MeTabBubbleZone.UPPER_ACCOUNT_ROW, MeTabBubbleZone.MENU_ROW) -> MeTabBubbleZone.UPPER_AND_MENU
            zoneSet == setOf(MeTabBubbleZone.UPPER_ACCOUNT_ROW, MeTabBubbleZone.OTHER) -> MeTabBubbleZone.UPPER_AND_OTHER
            zoneSet == setOf(MeTabBubbleZone.MENU_ROW, MeTabBubbleZone.OTHER) -> MeTabBubbleZone.MENU_AND_OTHER
            else -> MeTabBubbleZone.ALL_ZONES
        }
        val bubbleClass = when {
            categorySet.isEmpty() -> MeTabBubbleCategory.NONE
            categorySet.size == 1 -> categorySet.first()
            else -> MeTabBubbleCategory.MIXED
        }

        val hasRightSelfBubble = blocks.any { b ->
            b.boundsNorm.size == 4 &&
                b.boundsNorm[1] in 148..859 &&
                b.text.trim() !in ME_TAB_LANDMARKS &&
                classifySide(b.boundsNorm) == ChatBubbleSide.RIGHT_SELF
        }
        val baseReject = meTabRejectionCode(blocks)
        val cause = when {
            blocks.isEmpty() -> MeTabFailureCause.OCR_TEXT_EMPTY
            cleanErr == "IN_APP_ACCOUNT_SWITCHED" -> MeTabFailureCause.IN_APP_ACCOUNT_SWITCHED
            cleanErr == "IN_APP_ACCOUNT_SWITCH_UI" -> MeTabFailureCause.IN_APP_ACCOUNT_SWITCH_UI
            cleanErr == "DUAL_APP_CHOOSER_ACTIVE" -> MeTabFailureCause.DUAL_APP_CHOOSER_ACTIVE
            cleanErr == "WECHAT_ACCOUNT_MISMATCH" -> MeTabFailureCause.WECHAT_ACCOUNT_MISMATCH
            baseReject == "PROFILE_ACTION" -> MeTabFailureCause.PROFILE_ACTION
            baseReject == "CHAT_INPUT" -> MeTabFailureCause.CHAT_INPUT
            baseReject == "MENU_BUBBLE" -> MeTabFailureCause.MENU_BUBBLE
            baseReject == "BUBBLE_ON_ME_LAYOUT" -> MeTabFailureCause.BUBBLE_ON_ME_LAYOUT
            baseReject == "BUBBLE_INCOMPLETE_LAYOUT" -> MeTabFailureCause.BUBBLE_INCOMPLETE_LAYOUT
            baseReject == "BUBBLE" -> MeTabFailureCause.BUBBLE
            baseReject == "CHAT_HEADER" -> MeTabFailureCause.CHAT_HEADER
            hasRightSelfBubble && !hasMeTabLandmarks -> MeTabFailureCause.RIGHT_SELF_BUBBLE
            cleanErr == "OCR_LOW_CONFIDENCE" -> MeTabFailureCause.LOW_CONFIDENCE
            landmarkState != MeTabLandmarkState.OK -> MeTabFailureCause.MISSING_LANDMARKS
            else -> MeTabFailureCause.ID_OR_RECHECK
        }

        val recheckState = resolveMeRecheckDiagnostic(blocks, expectedWechatId.trim())
        val secondPassState = resolveSecondPassDiagState(blocks)
        val menuRecheckState = resolveMenuRegionRecheckState(blocks, debugBuild = debugBuild)
        val nonMeSource = resolveMenuNonMeContextSource(blocks, debugBuild = debugBuild)
        val menuRecheckSuffix = if (debugBuild) {
            " menu_recheck=${menuRecheckState.name} non_me_source=${nonMeSource.name}"
        } else {
            ""
        }
        "me_cause=${cause.name} bubble_zone=${bubbleZone.name} bubble_class=${bubbleClass.name} " +
            "landmarks=${landmarkState.name} recheck=${recheckState.name} " +
            "me_layout=${menuAnalysis.detail.name} second_pass=${secondPassState.name}$menuRecheckSuffix"
    }.getOrElse {
        val menuRecheckSuffix = if (debugBuild) {
            " menu_recheck=${MeMenuRegionRecheckState.NOT_RUN.name} non_me_source=${MeNonMeContextSource.NONE.name}"
        } else {
            ""
        }
        "me_cause=${MeTabFailureCause.DIAGNOSTIC_ERROR.name} bubble_zone=${MeTabBubbleZone.NONE.name} " +
            "bubble_class=${MeTabBubbleCategory.NONE.name} landmarks=${MeTabLandmarkState.MISSING.name} " +
            "recheck=${MeTabRecheckState.ID_NOT_FOUND.name} " +
            "me_layout=${MeTabLayoutFailureDetail.ID_LABEL_MISSING.name} second_pass=${OcrSecondPassDiagState.NOT_RUN.name}$menuRecheckSuffix"
    }

    private fun resolveMeRecheckDiagnostic(
        blocks: List<OcrLineBlock>,
        expected: String,
    ): MeTabRecheckState {
        if (blocks.isEmpty()) return MeTabRecheckState.ID_NOT_FOUND
        if (collectObservedMeWechatIds(blocks).hasConflict) {
            return MeTabRecheckState.ID_DISAGREEMENT
        }
        val upper = blocks.filter { it.boundsNorm.size != 4 || it.boundsNorm[1] <= 560 }
        val directRow = upper.singleOrNull { meAccount(it.text.trim()) != null }
        if (directRow != null) {
            val id = meAccount(directRow.text.trim()).orEmpty()
            val validDirect = directRow.recheckedMeId == id &&
                (isEligibleForSecondPass(directRow.confidence) || (hasSpuriousIdStroke(directRow) && hasValidHighConfidence(directRow.confidence)))
            val corroborated = validDirect || hasCorroboratedTextConfidence(directRow, allowWechatIdLabelColonFold = true)
            if (corroborated) {
                return if (expected.isNotEmpty() && id != expected) {
                    MeTabRecheckState.ID_MISMATCH
                } else {
                    MeTabRecheckState.OK
                }
            }
            return when (meConfidenceCode(blocks)) {
                "MENU_UNCLEAR" -> MeTabRecheckState.MENU_UNCLEAR
                "ID_INVALID_SCORE" -> MeTabRecheckState.ID_INVALID_SCORE
                "ID_INCOMPLETE_LAYOUT" -> MeTabRecheckState.ID_INCOMPLETE_LAYOUT
                "ID_SECOND_UNCLEAR" -> MeTabRecheckState.ID_SECOND_UNCLEAR
                "ID_SECOND_LABEL" -> MeTabRecheckState.ID_SECOND_LABEL
                "ID_DISAGREEMENT" -> MeTabRecheckState.ID_DISAGREEMENT
                else -> MeTabRecheckState.ID_CROP_UNCLEAR
            }
        }
        val strokeRow = upper.firstOrNull { hasSpuriousIdStroke(it) }
        if (strokeRow != null) {
            val strokeId = meAccount(strokeRow.text.trim().removePrefix("|")).orEmpty()
            if (strokeRow.recheckedMeId.isNotEmpty() && strokeRow.recheckedMeId == strokeId && hasValidHighConfidence(strokeRow.confidence)) {
                return if (expected.isNotEmpty() && strokeId != expected) {
                    MeTabRecheckState.ID_MISMATCH
                } else {
                    MeTabRecheckState.OK
                }
            }
            return MeTabRecheckState.ID_SPLIT_OR_STROKE_UNCLEAR
        }
        val splitLabelBlock = upper.firstOrNull {
            WECHAT_ID_LABEL_ONLY_REGEX.matches(it.text.trim()) && it.boundsNorm.size == 4
        }
        if (splitLabelBlock != null) {
            val labelConfValid = hasCorroboratedTextConfidence(splitLabelBlock, allowWechatIdLabelColonFold = true)
            val labelRowY = (splitLabelBlock.boundsNorm[1] + splitLabelBlock.boundsNorm[3]) / 2
            val adjValue = upper.firstOrNull { b ->
                if (b.boundsNorm.size != 4) return@firstOrNull false
                val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                val txt = b.text.trim()
                abs(cy - labelRowY) <= 16 &&
                    (b.boundsNorm[0] - splitLabelBlock.boundsNorm[2]) in -8..85 &&
                    !WECHAT_ID_LABEL_ONLY_REGEX.matches(txt) &&
                    WeChatInAppAccountDetector.isValidFullWechatId(txt)
            }
            if (adjValue != null) {
                val adjTxt = adjValue.text.trim()
                if (labelConfValid && hasCorroboratedTextConfidence(adjValue, allowWechatIdLabelColonFold = false)) {
                    return if (expected.isNotEmpty() && adjTxt != expected) {
                        MeTabRecheckState.ID_MISMATCH
                    } else {
                        MeTabRecheckState.OK
                    }
                }
                return MeTabRecheckState.ID_LOW_CONFIDENCE
            }
            return MeTabRecheckState.ID_SPLIT_OR_STROKE_UNCLEAR
        }
        val anyWxidMatch = upper.any { ME_TAB_WXID_REGEX.containsMatchIn(it.text.trim()) }
        if (anyWxidMatch) {
            return MeTabRecheckState.ID_LOW_CONFIDENCE
        }
        return MeTabRecheckState.ID_NOT_FOUND
    }

    internal fun diagnosePrivateChatFailure(
        blocks: List<OcrLineBlock>,
        errorCode: String,
        conservativeManagerMode: Boolean = false,
        returnOverlapDetail: PrivateChatFailureDetail? = null,
    ): String = runCatching {
        val cleanErr = errorCode.trim()
        val measuredInputBarTopNorm = resolveMeasuredInputBarTopNorm(blocks)
        // input_chrome must reflect actual input bar chrome blocks, never bubble proof alone.
        val hasInputChrome = blocks.any { isCredibleBottomInputBarOcrChrome(it, measuredInputBarTopNorm) }
        val hasBubbles = blocks.any { it.hasBubbleContainerProof }
        val clustered = if (blocks.isNotEmpty()) {
            clusterOcrLineBoxes(
                blocks = blocks,
                conservativeManagerMode = conservativeManagerMode,
                measuredInputBarTopNorm = measuredInputBarTopNorm,
            )
        } else {
            null
        }
        val parsed = if (clustered != null) {
            parseVisiblePrivateChat(
                boxes = clustered.boxes,
                requiredTargetName = null,
                hasUncertainInboundBoundary = clustered.hasUncertainInboundBoundary,
                measuredInputBarTopNorm = measuredInputBarTopNorm,
            )
        } else {
            null
        }
        val hasAmbiguousSide = parsed?.items?.any { it.side == ChatBubbleSide.AMBIGUOUS } == true
        val hasLowConfMsg = parsed?.let {
            it.hasLowConfidenceInbound || it.hasUncertainNoticeOrBubble || it.items.any { item -> !item.hasCorroboratedConfidence }
        } ?: false

        val detail: PrivateChatFailureDetail = when {
            returnOverlapDetail != null -> returnOverlapDetail
            blocks.isEmpty() || cleanErr == "OCR_TEXT_EMPTY" -> PrivateChatFailureDetail.NO_OCR_TEXT
            cleanErr == "OCR_BUBBLE_BOUNDARY_UNCERTAIN" || clustered?.hasUncertainInboundBoundary == true ->
                PrivateChatFailureDetail.BUBBLE_BOUNDARY_UNCERTAIN
            cleanErr == "CHAT_HEADER_MISSING" -> PrivateChatFailureDetail.NO_HEADER_TEXT
            cleanErr == "GROUP_CHAT_FORBIDDEN" -> PrivateChatFailureDetail.GROUP_CHAT_SIGNALS
            cleanErr == "CHAT_TITLE_MISMATCH" || cleanErr == "RETURN_CHAT_TITLE_MISMATCH" ->
                PrivateChatFailureDetail.TITLE_MISMATCH
            cleanErr == "PAIRING_CODE_MISMATCH_OR_MISSING" || cleanErr == "RETURN_PAIRING_CODE_MISMATCH" ->
                PrivateChatFailureDetail.PAIRING_CODE_MISMATCH
            cleanErr == "RETURN_CHAT_WINDOW_MISMATCH" -> PrivateChatFailureDetail.WINDOW_ID_CHANGED_FROM_CHAT
            cleanErr == "OCR_LOW_CONFIDENCE" -> PrivateChatFailureDetail.HEADER_OR_BUBBLE_LOW_CONFIDENCE
            cleanErr in setOf("IN_APP_ACCOUNT_SWITCH_UI", "DUAL_APP_CHOOSER_ACTIVE", "IN_APP_ACCOUNT_SWITCHED", "CLONE_WINDOW_FORBIDDEN") ->
                PrivateChatFailureDetail.CONTEXT_BLOCKED
            cleanErr == "NOT_IN_PRIVATE_CHAT" -> {
                val bottomTabHits = blocks.count { b ->
                    b.boundsNorm.size == 4 && b.boundsNorm[1] >= 860 && b.text.trim() in setOf("微信", "通讯录", "发现", "我")
                }
                val hasMeWxidHeader = blocks.any { b ->
                    b.boundsNorm.size == 4 && b.boundsNorm[1] <= 560 &&
                        (ME_TAB_WXID_REGEX.containsMatchIn(b.text.trim()) || WECHAT_ID_LABEL_PREFIX_REGEX.matches(b.text.trim()))
                }
                when {
                    bottomTabHits >= 2 -> PrivateChatFailureDetail.HOME_BOTTOM_TABS
                    blocks.any { (resolveHighConfidenceLayoutText(it, PROFILE_ACTION_LANDMARKS) ?: it.text.trim()) in PROFILE_ACTION_LANDMARKS } ->
                        PrivateChatFailureDetail.PROFILE_ACTION
                    blocks.any { it.text.trim() in NON_CHAT_PAGE_MARKERS } -> PrivateChatFailureDetail.NON_CHAT_MARKERS
                    blocks.any { it.text.trim() in ME_TAB_LANDMARKS } -> PrivateChatFailureDetail.ME_TAB_LANDMARKS
                    !hasChatContextOcr(blocks) && hasMeWxidHeader -> PrivateChatFailureDetail.ME_OR_PROFILE_WXID_HEADER
                    else -> PrivateChatFailureDetail.NON_CHAT_SCREEN
                }
            }
            cleanErr == "CHAT_ANCHOR_INSUFFICIENT" -> when {
                parsed == null || parsed.items.isEmpty() -> PrivateChatFailureDetail.NO_MESSAGE_ITEMS
                parsed.hasUncertainInboundBoundary -> PrivateChatFailureDetail.BUBBLE_BOUNDARY_UNCERTAIN
                parsed.items.none { it.side == ChatBubbleSide.LEFT_INBOUND || it.side == ChatBubbleSide.RIGHT_SELF } -> {
                    if (hasAmbiguousSide) PrivateChatFailureDetail.SIDE_AMBIGUOUS_ONLY else PrivateChatFailureDetail.SYSTEM_OR_TIME_ONLY
                }
                parsed.items.any { (it.side == ChatBubbleSide.LEFT_INBOUND || it.side == ChatBubbleSide.RIGHT_SELF) && !it.hasCorroboratedConfidence } ->
                    PrivateChatFailureDetail.MESSAGE_LOW_CONFIDENCE
                else -> PrivateChatFailureDetail.MESSAGE_TOO_SHORT_OR_EMPTY
            }
            else -> PrivateChatFailureDetail.PRIVATE_CHAT_CHECK_FAILED
        }
        "chat_detail=${detail.name} input_chrome=$hasInputChrome bubbles=$hasBubbles " +
            "ambiguous_side=$hasAmbiguousSide low_conf=$hasLowConfMsg"
    }.getOrElse {
        "chat_detail=${PrivateChatFailureDetail.DIAGNOSTIC_ERROR.name} input_chrome=false bubbles=false ambiguous_side=false low_conf=false"
    }

    internal fun diagnoseSingleChatInfoFailure(
        blocks: List<OcrLineBlock>,
        errorCode: String,
    ): String = runCatching {
        val cleanErr = errorCode.trim()
        // Mirror validateSingleChatInfoOcr: require >= 2 distinct landmarks in SINGLE_CHAT_INFO_LANDMARKS.
        val highConfidenceTexts = blocks.mapNotNull { b ->
            resolveHighConfidenceLayoutText(b, SINGLE_CHAT_INFO_LANDMARKS)
                ?: b.text.trim().takeIf { hasValidHighConfidence(b.confidence) && it.isNotEmpty() }
        }
        val hasProfileMarkers = highConfidenceTexts.any { t ->
            t.startsWith("微信号：") || t.startsWith("微信号:") || t == "发消息" || t == "朋友权限"
        }
        val highConfDistinctHits = SINGLE_CHAT_INFO_LANDMARKS.count { mark ->
            highConfidenceTexts.any { it.contains(mark) }
        }
        val rawDistinctHits = SINGLE_CHAT_INFO_LANDMARKS.count { mark ->
            blocks.any { b ->
                b.text.trim().contains(mark) || b.secondaryText.trim().contains(mark)
            }
        }
        val enoughRawLandmarks = rawDistinctHits >= 2
        val infoDetail: ChatInfoFailureDetail = when (cleanErr) {
            "OCR_TEXT_EMPTY" -> ChatInfoFailureDetail.NO_OCR_TEXT
            "GROUP_CHAT_FORBIDDEN" -> ChatInfoFailureDetail.GROUP_INFO_MARKERS
            "OCR_LOW_CONFIDENCE" -> ChatInfoFailureDetail.NO_HIGH_CONF_TEXT
            "RETURNED_TO_CHAT_LIST" -> ChatInfoFailureDetail.HOME_BOTTOM_TABS
            "WINDOW_NOT_ADVANCED_TO_CHAT_INFO" -> ChatInfoFailureDetail.WINDOW_ID_NOT_ADVANCED
            "RETURN_CHAT_INFO_WINDOW_MISMATCH" -> ChatInfoFailureDetail.WINDOW_ID_MISMATCH
            "NOT_SINGLE_CHAT_INFO" -> when {
                hasProfileMarkers -> ChatInfoFailureDetail.PROFILE_MARKERS_ON_INFO
                enoughRawLandmarks && highConfDistinctHits < 2 -> ChatInfoFailureDetail.INFO_LANDMARKS_LOW_CONFIDENCE
                else -> ChatInfoFailureDetail.INFO_LANDMARKS_MISSING
            }
            else -> ChatInfoFailureDetail.CHAT_INFO_CHECK_FAILED
        }
        "info_detail=${infoDetail.name} raw_info_landmarks=$enoughRawLandmarks"
    }.getOrElse {
        "info_detail=${ChatInfoFailureDetail.DIAGNOSTIC_ERROR.name} raw_info_landmarks=false"
    }

    internal fun diagnoseContactProfileFailure(
        blocks: List<OcrLineBlock>,
        errorCode: String,
    ): String = runCatching {
        val cleanErr = errorCode.trim()
        val hasRawProfileLandmark = blocks.any {
            it.text.trim() in PROFILE_ACTION_LANDMARKS || it.secondaryText.trim() in PROFILE_ACTION_LANDMARKS
        }
        val hasHighProfileLandmark = blocks.any {
            resolveHighConfidenceLayoutText(it, PROFILE_ACTION_LANDMARKS) != null
        }
        val idRes = resolveProfileIdFromOcr(blocks)
        var hasWxidLabel = idRes.observed.sawWechatLabel || idRes.fromRecheck
        val hasInvalidFormatOrSplit = idRes.observed.sawIncompleteLabelOrSplit
        val effectiveLowConfWxid = idRes.extractedId.isEmpty() && idRes.effectiveLowConfidence
        val detail: ContactProfileFailureDetail = when (cleanErr) {
            "OCR_TEXT_EMPTY" -> ContactProfileFailureDetail.NO_OCR_TEXT
            "WINDOW_NOT_ADVANCED_TO_PROFILE" -> ContactProfileFailureDetail.WINDOW_ID_NOT_ADVANCED
            "CONTACT_WECHAT_ID_MISMATCH" -> ContactProfileFailureDetail.WXID_MISMATCH
            "STABLE_CONTACT_EVIDENCE_INVALID" -> ContactProfileFailureDetail.WXID_CONFLICTS_WITH_PAIRING
            "CONTACT_PROFILE_TITLE_MISMATCH" -> ContactProfileFailureDetail.PROFILE_CHAT_TITLE_MISMATCH
            "CONTACT_PROFILE_TARGET_MISMATCH" -> ContactProfileFailureDetail.PROFILE_TARGET_TITLE_MISMATCH
            "CONTACT_IS_SELF_ACCOUNT" -> ContactProfileFailureDetail.WXID_MATCHES_SELF_PRIMARY
            "CONTACT_WECHAT_ID_LABEL_MISSING" -> ContactProfileFailureDetail.WXID_LABEL_MISSING
            "CONTACT_WECHAT_ID_INCOMPLETE" -> ContactProfileFailureDetail.WXID_FORMAT_OR_SPLIT_INVALID
            "CONTACT_WECHAT_ID_UNOBSERVABLE" -> ContactProfileFailureDetail.WXID_VALUE_MISSING
            "CONTACT_DISPLAY_NAME_MISSING" -> ContactProfileFailureDetail.PROFILE_TITLE_MISSING
            "IN_APP_ACCOUNT_SWITCH_UI", "DUAL_APP_CHOOSER_ACTIVE" -> ContactProfileFailureDetail.CONTEXT_BLOCKED
            "NOT_CONTACT_PROFILE_PAGE" -> when {
                blocks.any { it.text.trim() in ME_TAB_EXCLUSIVE_LANDMARKS } -> ContactProfileFailureDetail.STILL_ON_ME_TAB
                hasChatContextOcr(blocks) -> ContactProfileFailureDetail.CHAT_OR_BUBBLE_PRESENT
                else -> ContactProfileFailureDetail.PROFILE_LANDMARKS_MISSING
            }
            "OCR_LOW_CONFIDENCE" -> when {
                !hasHighProfileLandmark && hasRawProfileLandmark -> ContactProfileFailureDetail.PROFILE_LANDMARK_LOW_CONFIDENCE
                effectiveLowConfWxid -> ContactProfileFailureDetail.WXID_LOW_CONFIDENCE
                else -> ContactProfileFailureDetail.PROFILE_TITLE_LOW_CONFIDENCE
            }
            else -> ContactProfileFailureDetail.PROFILE_CHECK_FAILED
        }
        val titleRecheckState = resolveProfileTitleRecheckState(blocks)
        "profile_detail=${detail.name} has_wxid_label=$hasWxidLabel wxid_format_incomplete=$hasInvalidFormatOrSplit wxid_low_conf=$effectiveLowConfWxid title_recheck=${titleRecheckState.name}"
    }.getOrElse {
        "profile_detail=${ContactProfileFailureDetail.DIAGNOSTIC_ERROR.name} has_wxid_label=false wxid_format_incomplete=false wxid_low_conf=false title_recheck=${ProfileTitleRecheckState.NOT_ATTEMPTED.name}"
    }

    private fun meAccount(text: String) = ME_TAB_WXID_REGEX.matchEntire(text.trim())?.groupValues?.get(1)

    internal fun hasSpuriousIdStroke(row: OcrLineBlock): Boolean {
        val text = row.text.trim()
        return row.boundsNorm.size == 4 && row.boundsNorm[1] in 0..299 &&
            text.startsWith("|") && meAccount(text.drop(1)) != null
    }

    internal data class ObservedMeWechatIds(
        val allLabeledFullIds: Set<String>,
        val corroboratedIds: Set<String>,
        val hasConflict: Boolean,
        val sawLowConfidenceCandidate: Boolean,
        val sawPartialOrInvalidCandidate: Boolean,
    )

    private fun isMeSplitNonIdToken(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty()) return true
        if (t in HOME_TAB_SLOTS_SET) return true
        return isProfileNonIdText(t)
    }

    internal fun collectObservedMeWechatIds(blocks: List<OcrLineBlock>): ObservedMeWechatIds {
        val allIds = LinkedHashSet<String>()
        val corroboratedIds = LinkedHashSet<String>()
        var sawLowConf = false
        var sawPartialOrInvalid = false

        data class SplitLabelAnchor(
            val block: OcrLineBlock,
            val confValid: Boolean,
            val inUpperRegion: Boolean,
        )
        val splitLabels = ArrayList<SplitLabelAnchor>()

        for (b in blocks) {
            val inUpperRegion = b.boundsNorm.size != 4 || b.boundsNorm[1] <= 560
            val reId = b.recheckedMeId.trim()
            if (reId.isNotEmpty()) {
                if (WeChatInAppAccountDetector.isValidFullWechatId(reId)) {
                    allIds.add(reId)
                } else {
                    sawPartialOrInvalid = true
                }
            }

            val secTxt = b.secondaryText.trim()
            if (secTxt.isNotEmpty()) {
                val secId = meAccount(secTxt)
                    ?: if (secTxt.startsWith("|")) meAccount(secTxt.drop(1)) else null
                if (secId != null) {
                    if (WeChatInAppAccountDetector.isValidFullWechatId(secId)) {
                        allIds.add(secId)
                    } else {
                        sawPartialOrInvalid = true
                    }
                }
            }

            val txt = b.text.trim()
            if (txt.isEmpty()) continue

            val inlineId = meAccount(txt)
            if (inlineId != null) {
                if (!WeChatInAppAccountDetector.isValidFullWechatId(inlineId)) {
                    sawPartialOrInvalid = true
                    continue
                }
                allIds.add(inlineId)
                val recheckedValid = inUpperRegion &&
                    reId.isNotEmpty() &&
                    reId == inlineId &&
                    isEligibleForSecondPass(b.confidence)
                if (recheckedValid || (inUpperRegion && hasCorroboratedTextConfidence(b, allowWechatIdLabelColonFold = true))) {
                    corroboratedIds.add(inlineId)
                } else {
                    sawLowConf = true
                }
                continue
            }

            val strokeId = if (txt.startsWith("|")) meAccount(txt.drop(1)) else null
            if (strokeId != null) {
                if (!WeChatInAppAccountDetector.isValidFullWechatId(strokeId)) {
                    sawPartialOrInvalid = true
                    continue
                }
                allIds.add(strokeId)
                val strokeRecheckedValid = inUpperRegion &&
                    hasSpuriousIdStroke(b) &&
                    reId.isNotEmpty() &&
                    reId == strokeId &&
                    (isEligibleForSecondPass(b.confidence) || hasValidHighConfidence(b.confidence))
                if (strokeRecheckedValid) {
                    corroboratedIds.add(strokeId)
                } else {
                    sawLowConf = true
                }
                continue
            }

            if (WECHAT_ID_LABEL_ONLY_REGEX.matches(txt)) {
                if (b.boundsNorm.size == 4) {
                    val confValid = hasCorroboratedTextConfidence(b, allowWechatIdLabelColonFold = true)
                    if (!confValid) {
                        sawLowConf = true
                    }
                    splitLabels.add(
                        SplitLabelAnchor(
                            block = b,
                            confValid = confValid,
                            inUpperRegion = inUpperRegion,
                        ),
                    )
                } else {
                    sawPartialOrInvalid = true
                }
                continue
            }

            if (WECHAT_ID_LABEL_PREFIX_REGEX.matches(txt)) {
                sawPartialOrInvalid = true
            }
        }

        for (label in splitLabels) {
            val labelBounds = label.block.boundsNorm
            val labelRowY = (labelBounds[1] + labelBounds[3]) / 2
            for (b in blocks) {
                if (b === label.block || b.boundsNorm.size != 4) continue
                val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                if (abs(cy - labelRowY) > 16 || (b.boundsNorm[0] - labelBounds[2]) !in -8..85) continue
                val adjTxt = b.text.trim()
                if (adjTxt.isEmpty() ||
                    WECHAT_ID_LABEL_ONLY_REGEX.matches(adjTxt) ||
                    WECHAT_ID_LABEL_PREFIX_REGEX.matchEntire(adjTxt) != null ||
                    isMeSplitNonIdToken(adjTxt)
                ) {
                    continue
                }
                val secAdj = b.secondaryText.trim()
                if (secAdj.isNotEmpty() &&
                    !WECHAT_ID_LABEL_ONLY_REGEX.matches(secAdj) &&
                    !isMeSplitNonIdToken(secAdj) &&
                    WeChatInAppAccountDetector.isValidFullWechatId(secAdj)
                ) {
                    allIds.add(secAdj)
                }
                if (WeChatInAppAccountDetector.isValidFullWechatId(adjTxt)) {
                    allIds.add(adjTxt)
                    val valueInUpper = b.boundsNorm[1] <= 560
                    if (label.inUpperRegion &&
                        valueInUpper &&
                        label.confValid &&
                        hasCorroboratedTextConfidence(b, allowWechatIdLabelColonFold = false)
                    ) {
                        corroboratedIds.add(adjTxt)
                    } else {
                        sawLowConf = true
                    }
                } else {
                    sawPartialOrInvalid = true
                }
            }
        }

        val hasConflict = allIds.size > 1 ||
            (corroboratedIds.size == 1 && allIds.any { it != corroboratedIds.single() })
        return ObservedMeWechatIds(
            allLabeledFullIds = allIds,
            corroboratedIds = corroboratedIds,
            hasConflict = hasConflict,
            sawLowConfidenceCandidate = sawLowConf,
            sawPartialOrInvalidCandidate = sawPartialOrInvalid,
        )
    }

    // Read a single row from the same consented frame. Never pass an expected
    // account to either recognizer or use this evidence for a contact or chat.
    internal suspend fun recheckMeId(
        blocks: List<OcrLineBlock>,
        readCrop: suspend (IntArray) -> List<OcrLineBlock>,
    ): List<OcrLineBlock> {
        if (collectObservedMeWechatIds(blocks).hasConflict) return blocks
        // A vertical stroke can be joined to the start of an OCR label. It can
        // select a crop, but cannot itself provide the label for verification.
        val row = blocks.singleOrNull { meAccount(it.text.trim().removePrefix("|")) != null } ?: return blocks
        val hasStroke = hasSpuriousIdStroke(row)
        if (!isEligibleForSecondPass(row.confidence) && !(hasStroke && hasValidHighConfidence(row.confidence))) return blocks
        if (!hasStroke && hasCorroboratedTextConfidence(row, allowWechatIdLabelColonFold = true)) return blocks
        val layout = if (hasStroke) blocks.map { if (it === row) it.copy(text = row.secondaryText) else it } else blocks
        if (row.boundsNorm.size != 4 || row.boundsNorm[1] !in 0..299 ||
            hasChatContextOcr(blocks) || detectOcrContextBlock(blocks) != null ||
            blocks.any {
                val t = it.text.trim()
                val st = it.secondaryText.trim()
                t in PROFILE_ACTION_LANDMARKS ||
                    (hasValidHighConfidence(it.secondaryConfidence) && st in PROFILE_ACTION_LANDMARKS) ||
                    t in NON_CHAT_PAGE_MARKERS ||
                    (hasValidHighConfidence(it.secondaryConfidence) && st in NON_CHAT_PAGE_MARKERS)
            } ||
            meMenuRows(layout).isEmpty()
        ) return blocks

        val id = meAccount(row.text.trim().removePrefix("|")) ?: return blocks
        val firstPeer = meAccount(row.secondaryText)
        if (row.secondaryText.isNotBlank() && firstPeer != id) return blocks
        val cropList = readCrop(row.boundsNorm)
        val crop = cropList.singleOrNull() ?: return blocks
        if (!isEligibleForSecondPass(crop.confidence) && !hasValidHighConfidence(crop.confidence)) return blocks
        val cropId = meAccount(crop.text)
        val cropPeer = meAccount(crop.secondaryText)
        if (cropId == null && crop.text.substringAfterLast(':').substringAfterLast('：').trim() != id) return blocks
        if ((cropId != null && cropId != id) || (crop.secondaryText.isNotBlank() && cropPeer != id)) return blocks

        // In addition to the first recognizer's exact ID, require a strong
        // independent model result AND a strong result on the enhanced crop.
        val originalPeerOk = firstPeer == id && hasValidHighConfidence(row.secondaryConfidence)
        val cropPeerOk = cropPeer == id && hasValidHighConfidence(crop.secondaryConfidence)
        val cropPrimaryOk = cropId == id && hasValidHighConfidence(crop.confidence)
        if (hasStroke && (!originalPeerOk || cropId != id)) return blocks
        if (!originalPeerOk && !(cropPeerOk && cropId == id)) return blocks
        if (!cropPeerOk && !cropPrimaryOk) return blocks
        return blocks.map { if (it === row) it.copy(recheckedMeId = id) else it }
    }

    internal fun extractConfirmedProfileIdFromSingleLine(rawLine: String): String? {
        if (rawLine.isEmpty() || '\n' in rawLine || '\r' in rawLine) return null
        val trimmed = rawLine.trim()
        val match = WECHAT_ID_LABEL_PREFIX_REGEX.matchEntire(trimmed) ?: return null
        val rhs = match.groupValues[1].trim()
        if (rhs.isEmpty() || rhs.any { it.isWhitespace() }) return null
        if (rhs.equals("微信号", ignoreCase = true) || rhs.equals("WeChatID", ignoreCase = true)) return null
        if (!WeChatInAppAccountDetector.isValidFullWechatId(rhs)) return null
        return rhs
    }

    /**
     * Normalize an ML Kit crop-corroborated inline WeChat ID line (e.g. "微信号: Dian DianMusic"
     * where the recognizer inserted a spurious space inside the Latin handle). Only used after an
     * independent crop pass produced the exact same canonical characters (mlkitCropCorroborated=true).
     */
    internal fun normalizeCorroboratedInlineWechatIdLine(rawLine: String): String? {
        if (rawLine.isEmpty() || '\n' in rawLine || '\r' in rawLine) return null
        val trimmed = rawLine.trim()
        val labelMatch = Regex("^(微信号|WeChat\\s*ID)\\s*[:：]", RegexOption.IGNORE_CASE).find(trimmed) ?: return null
        val label = if (labelMatch.groupValues[1].contains("微信号")) "微信号" else "WeChat ID"
        val compactRhs = trimmed.substring(labelMatch.range.last + 1).replace(Regex("\\s+"), "").trim()
        if (compactRhs.isEmpty() || compactRhs.equals("微信号", ignoreCase = true) ||
            compactRhs.equals("WeChatID", ignoreCase = true)
        ) return null
        return compactRhs.takeIf { WeChatInAppAccountDetector.isValidFullWechatId(it) }?.let { "$label:$it" }
    }

    internal data class ProfileInkStripCandidate(
        val tightBoundsNorm: IntArray,
        val safeClampNorm: IntArray,
    )

    internal data class ProfileStripReadOutcome(
        val result: LocalScreenOcrCapture.SecondaryLineResult? = null,
        val interrupted: Boolean = false,
        val budgetExhausted: Boolean = false,
    )

    internal data class ObservedProfileLabeledIds(
        val allLabeledFullIds: Set<String>,
        val corroboratedIds: Set<String>,
        val sawWechatLabel: Boolean,
        val sawIncompleteLabelOrSplit: Boolean,
        val hasLowConfidenceCandidate: Boolean,
        val hasConflict: Boolean,
    )

    internal fun clampNormalizedRect(x1: Int, y1: Int, x2: Int, y2: Int): IntArray? {
        val nx1 = x1.coerceIn(0, 999)
        val ny1 = y1.coerceIn(0, 999)
        val nx2 = x2.coerceIn(0, 1000)
        val ny2 = y2.coerceIn(0, 1000)
        if (nx2 <= nx1 || ny2 <= ny1) return null
        return intArrayOf(nx1, ny1, nx2, ny2)
    }

    private val NON_ID_PROFILE_FIELD_PREFIXES = listOf(
        "昵称",
        "Nickname",
        "备注",
        "Remark",
        "地区",
        "Region",
        "签名",
        "个性签名",
        "Bio",
        "Signature",
        "来源",
        "Source",
        "朋友权限",
        "Friend Permissions",
        "朋友圈",
        "Moments",
        "设置备注",
        "更多信息",
        "标签",
        "Tags",
    )

    internal fun isProfileNonIdText(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty()) return false
        if (t in PROFILE_NON_TITLE_LABELS ||
            t in PROFILE_ACTION_LANDMARKS ||
            t in PROFILE_SECTION_STOP_LANDMARKS ||
            t in ME_TAB_LANDMARKS ||
            t in CHAT_INPUT_OCR_CHROME ||
            t in NON_CHAT_PAGE_MARKERS
        ) {
            return true
        }
        if (TIME_BAR_REGEX.matches(t) || STATUS_BAR_REGEX.matches(t)) return true
        return NON_ID_PROFILE_FIELD_PREFIXES.any { prefix ->
            t.equals(prefix, ignoreCase = true) ||
                t.startsWith("$prefix:", ignoreCase = true) ||
                t.startsWith("$prefix：", ignoreCase = true) ||
                t.startsWith("$prefix ", ignoreCase = true)
        }
    }

    internal fun isOtherNonIdFieldLabel(raw: String): Boolean {
        val t = raw.trim().trimEnd(':', '：')
        if (t.isEmpty()) return false
        return NON_ID_PROFILE_FIELD_PREFIXES.any { prefix -> t.equals(prefix, ignoreCase = true) }
    }

    // Require true vertical row overlap (>= 50% of shorter box height), close row centers, comparable line height,
    // and value positioned to the right of the label on the SAME single horizontal text row.
    internal fun isSameSplitLabelValueRow(labelBounds: IntArray, valueBounds: IntArray): Boolean {
        if (labelBounds.size != 4 || valueBounds.size != 4) return false
        val labelTop = labelBounds[1]
        val labelBottom = labelBounds[3]
        val valueTop = valueBounds[1]
        val valueBottom = valueBounds[3]
        val labelH = (labelBottom - labelTop).coerceAtLeast(1)
        val valueH = (valueBottom - valueTop).coerceAtLeast(1)
        val overlapH = minOf(labelBottom, valueBottom) - maxOf(labelTop, valueTop)
        val minH = minOf(labelH, valueH)
        val maxH = maxOf(labelH, valueH)
        if (overlapH <= 0 || overlapH * 2 < minH) return false
        if (maxH > minH * 2 + 4) return false
        val labelCy = (labelTop + labelBottom) / 2
        val valueCy = (valueTop + valueBottom) / 2
        val maxCenterDelta = maxOf(4, (maxH * 0.45f).toInt())
        if (abs(valueCy - labelCy) > maxCenterDelta) return false
        val minHorizontalLeft = labelBounds[2] - minOf(12, labelH)
        return valueBounds[0] >= labelBounds[0] &&
            valueBounds[0] >= minHorizontalLeft &&
            valueBounds[2] > labelBounds[2]
    }

    internal data class ProfileIdResolution(
        val observed: ObservedProfileLabeledIds,
        val extractedId: String,
        val effectiveLowConfidence: Boolean,
        val fromRecheck: Boolean,
    )

    internal fun collectObservedProfileLabeledIds(blocks: List<OcrLineBlock>): ObservedProfileLabeledIds {
        val allIds = LinkedHashSet<String>()
        val corroboratedIds = LinkedHashSet<String>()
        var sawLabel = false
        var sawIncompleteOrSplit = false
        var hasLowConf = false
        val primaryTitle = extractUpperProfileTitleBlock(blocks)
        val otherFieldLabels = blocks.filter { b ->
            b.boundsNorm.size == 4 && b.boundsNorm[1] in 0..760 && isOtherNonIdFieldLabel(b.text)
        }
        data class SplitLabelAnchor(val bounds: IntArray, val confValid: Boolean)
        val splitLabels = ArrayList<SplitLabelAnchor>()

        for (b in blocks) {
            if (b.boundsNorm.size != 4 || b.boundsNorm[1] !in 0..760) continue
            // Exclude synthesized recheck block from being treated as an independent primary observation.
            val isSyntheticRecheck = b.recheckedProfileId.isNotEmpty() && b.text.isBlank()
            if (!isSyntheticRecheck) {
                val secId = extractConfirmedProfileIdFromSingleLine(b.secondaryText)
                if (secId != null) {
                    allIds.add(secId)
                }
            }
            val candidate = b.text.trim()
            if (candidate.isEmpty()) continue
            if (candidate == "微信号" || candidate == "微信号：" ||
                candidate.equals("WeChat ID", ignoreCase = true) ||
                candidate.equals("WeChat ID:", ignoreCase = true) ||
                WECHAT_ID_LABEL_ONLY_REGEX.matches(candidate)
            ) {
                sawLabel = true
                val confValid = hasCorroboratedTextConfidence(b, allowWechatIdLabelColonFold = true)
                if (!confValid) {
                    hasLowConf = true
                }
                splitLabels.add(SplitLabelAnchor(b.boundsNorm, confValid))
            } else {
                val inlineMatch = WECHAT_ID_LABEL_PREFIX_REGEX.matchEntire(candidate)
                if (inlineMatch != null) {
                    sawLabel = true
                    val rhs = inlineMatch.groupValues[1].trim()
                    val singleLineId = if (b.mlkitCropCorroborated) {
                        normalizeCorroboratedInlineWechatIdLine(candidate)?.let { extractConfirmedProfileIdFromSingleLine(it) }
                    } else {
                        extractConfirmedProfileIdFromSingleLine(candidate)
                    }
                    val corroboratedInlineId = if (singleLineId == null && b.mlkitCropCorroborated) {
                        normalizeCorroboratedInlineWechatIdLine(candidate)
                    } else {
                        null
                    }
                    val resolvedLineId = singleLineId ?: corroboratedInlineId
                    if (resolvedLineId != null) {
                        allIds.add(resolvedLineId)
                        if (hasCorroboratedTextConfidence(b, allowWechatIdLabelColonFold = true)) {
                            corroboratedIds.add(resolvedLineId)
                        } else {
                            hasLowConf = true
                        }
                    } else {
                        sawIncompleteOrSplit = true
                        val confValid = hasCorroboratedTextConfidence(b, allowWechatIdLabelColonFold = true)
                        if (!confValid && rhs.isNotEmpty()) {
                            hasLowConf = true
                        }
                        splitLabels.add(SplitLabelAnchor(b.boundsNorm, confValid))
                    }
                }
            }
        }

        for (label in splitLabels) {
            for (b in blocks) {
                if (b.boundsNorm.size != 4 || b.boundsNorm[1] !in 0..760) continue
                if (b === primaryTitle) continue
                if (!isSameSplitLabelValueRow(label.bounds, b.boundsNorm)) continue
                val t = b.text.trim()
                if (t.isEmpty() ||
                    t == "微信号" ||
                    t == "微信号：" ||
                    t.equals("WeChat ID", ignoreCase = true) ||
                    t.equals("WeChat ID:", ignoreCase = true) ||
                    WECHAT_ID_LABEL_PREFIX_REGEX.matchEntire(t) != null ||
                    isProfileNonIdText(t) ||
                    otherFieldLabels.any { other -> other !== b && isSameSplitLabelValueRow(other.boundsNorm, b.boundsNorm) }
                ) {
                    continue
                }
                if (WeChatInAppAccountDetector.isValidFullWechatId(t)) {
                    allIds.add(t)
                    if (label.confValid && hasCorroboratedTextConfidence(b, allowWechatIdLabelColonFold = false)) {
                        corroboratedIds.add(t)
                    } else {
                        hasLowConf = true
                    }
                } else {
                    sawIncompleteOrSplit = true
                }
                val st = b.secondaryText.trim()
                if (st.isNotEmpty() && !isProfileNonIdText(st) && WeChatInAppAccountDetector.isValidFullWechatId(st)) {
                    allIds.add(st)
                }
            }
        }

        val hasConflict = allIds.size > 1 || (corroboratedIds.size == 1 && allIds.any { it != corroboratedIds.single() })
        return ObservedProfileLabeledIds(
            allLabeledFullIds = allIds,
            corroboratedIds = corroboratedIds,
            sawWechatLabel = sawLabel,
            sawIncompleteLabelOrSplit = sawIncompleteOrSplit,
            hasLowConfidenceCandidate = hasLowConf,
            hasConflict = hasConflict,
        )
    }

    internal fun resolveProfileIdFromOcr(blocks: List<OcrLineBlock>): ProfileIdResolution {
        val observed = collectObservedProfileLabeledIds(blocks)
        if (!observed.hasConflict &&
            observed.corroboratedIds.size == 1 &&
            observed.allLabeledFullIds.all { it == observed.corroboratedIds.single() }
        ) {
            return ProfileIdResolution(
                observed = observed,
                extractedId = observed.corroboratedIds.single(),
                effectiveLowConfidence = false,
                fromRecheck = false,
            )
        }
        if (!observed.hasConflict) {
            val recheckedBlock = blocks.filter { it.recheckedProfileId.isNotEmpty() }.singleOrNull()
            if (recheckedBlock != null &&
                observed.allLabeledFullIds.all { it == recheckedBlock.recheckedProfileId } &&
                recheckedBlock.boundsNorm.size == 4 &&
                recheckedBlock.boundsNorm[1] <= 760 &&
                hasValidHighConfidence(recheckedBlock.secondaryConfidence) &&
                extractConfirmedProfileIdFromSingleLine(recheckedBlock.secondaryText) == recheckedBlock.recheckedProfileId
            ) {
                return ProfileIdResolution(
                    observed = observed,
                    extractedId = recheckedBlock.recheckedProfileId,
                    effectiveLowConfidence = false,
                    fromRecheck = true,
                )
            }
        }
        return ProfileIdResolution(
            observed = observed,
            extractedId = "",
            effectiveLowConfidence = observed.hasLowConfidenceCandidate || observed.hasConflict,
            fromRecheck = false,
        )
    }

    private fun estimateDominantBgRgb(
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        scanLeftPx: Int,
        scanTopPx: Int,
        scanRightPx: Int,
        scanBotPx: Int,
    ): Pair<Int, Int> {
        val zoneW = (scanRightPx - scanLeftPx + 1).coerceAtLeast(1)
        val zoneH = (scanBotPx - scanTopPx + 1).coerceAtLeast(1)
        val bgSamplesX = 16
        val bgSamplesY = minOf(12, zoneH).coerceAtLeast(2)
        val bucketCounts = IntArray(32)
        val bucketRgbSum = LongArray(32 * 3)
        for (sy in 0 until bgSamplesY) {
            val py = (scanTopPx + (sy * (zoneH - 1)) / maxOf(1, bgSamplesY - 1)).coerceIn(scanTopPx, minOf(scanBotPx, heightPx - 1))
            for (sx in 0 until bgSamplesX) {
                val px = (scanLeftPx + (sx * (zoneW - 1)) / maxOf(1, bgSamplesX - 1)).coerceIn(scanLeftPx, minOf(scanRightPx, widthPx - 1))
                val c = pixelReader(px, py)
                val luma = pixelLuma(c)
                val bIdx = (luma ushr 3).coerceIn(0, 31)
                bucketCounts[bIdx]++
                bucketRgbSum[bIdx * 3] += ((c ushr 16) and 0xFF).toLong()
                bucketRgbSum[bIdx * 3 + 1] += ((c ushr 8) and 0xFF).toLong()
                bucketRgbSum[bIdx * 3 + 2] += (c and 0xFF).toLong()
            }
        }
        var bestBucket = 0
        for (i in 1 until 32) {
            if (bucketCounts[i] > bucketCounts[bestBucket]) bestBucket = i
        }
        val bgCnt = maxOf(1, bucketCounts[bestBucket])
        val bgR = (bucketRgbSum[bestBucket * 3] / bgCnt).toInt().coerceIn(0, 255)
        val bgG = (bucketRgbSum[bestBucket * 3 + 1] / bgCnt).toInt().coerceIn(0, 255)
        val bgB = (bucketRgbSum[bestBucket * 3 + 2] / bgCnt).toInt().coerceIn(0, 255)
        val bgRgb = (0xFF shl 24) or (bgR shl 16) or (bgG shl 8) or bgB
        return bgRgb to pixelLuma(bgRgb)
    }

    private fun isProfileCandidateLayout(blocks: List<OcrLineBlock>): Boolean {
        if (blocks.isEmpty()) return false
        if (detectOcrContextBlock(blocks) != null) return false
        if (hasChatContextOcr(blocks)) return false
        if (blocks.any { it.text.trim() in ME_TAB_EXCLUSIVE_LANDMARKS || it.secondaryText.trim() in ME_TAB_EXCLUSIVE_LANDMARKS }) {
            return false
        }
        return blocks.any {
            val t = it.text.trim()
            val st = it.secondaryText.trim()
            t in PROFILE_ACTION_LANDMARKS ||
                (hasValidHighConfidence(it.secondaryConfidence) && st in PROFILE_ACTION_LANDMARKS)
        }
    }

    internal fun shouldConsiderProfileTitleRecheck(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
    ): Boolean {
        if (!isProfileCandidateLayout(blocks)) return false
        return detectProfileTitleIconSplitFromPixels(blocks, widthPx, heightPx, pixelReader) != null
    }

    internal fun shouldRunProfileTitleRecheckAfterSegmentation(blocks: List<OcrLineBlock>): Boolean {
        if (!isProfileCandidateLayout(blocks)) return false
        return blocks.any { resolveHighConfidenceLayoutText(it, PROFILE_ACTION_LANDMARKS) != null }
    }

    private fun pixelChromaAndSat255(rgb: Int): Pair<Int, Int> {
        val r = (rgb ushr 16) and 0xFF
        val g = (rgb ushr 8) and 0xFF
        val b = rgb and 0xFF
        val maxC = maxOf(r, g, b)
        val minC = minOf(r, g, b)
        val chroma = maxC - minC
        val sat255 = if (maxC <= 0) 0 else (chroma * 255) / maxC
        return chroma to sat255
    }

    private fun isHighChromaAccentPixel(rgb: Int, bgChroma: Int): Boolean {
        val (chroma, sat255) = pixelChromaAndSat255(rgb)
        return chroma >= 64 && sat255 >= 64 && (chroma - bgChroma) >= 48
    }

    private fun isCompactUniformAccentDecorativeIcon(
        pixelReader: (px: Int, py: Int) -> Int,
        bgRgb: Int,
        bgLuma: Int,
        bgChroma: Int,
        minX: Int,
        minY: Int,
        maxX: Int,
        maxY: Int,
        nameH: Int,
    ): Boolean {
        val w = maxX - minX + 1
        val h = maxY - minY + 1
        if (w <= 0 || h <= 0 || w > 128 || h > 128) return false
        // Compact vertically-inset square-ish icon morphology (rejects full-height colored CJK & wide text words).
        if (h < maxOf(6, (nameH * 0.42f).toInt()) || h > (nameH * 0.86f).toInt()) return false
        if (w > nameH) return false
        val aspect = w.toFloat() / h.toFloat()
        if (aspect < 0.65f || aspect > 1.45f) return false

        val mask = BooleanArray(w * h)
        var totalInk = 0
        var highChromaCount = 0
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        for (y in minY..maxY) {
            val rowBase = (y - minY) * w
            for (x in minX..maxX) {
                val c = pixelReader(x, y)
                if (!isInkPixel(c, bgRgb, bgLuma)) continue
                mask[rowBase + (x - minX)] = true
                totalInk++
                if (isHighChromaAccentPixel(c, bgChroma)) {
                    highChromaCount++
                    sumR += ((c ushr 16) and 0xFF)
                    sumG += ((c ushr 8) and 0xFF)
                    sumB += (c and 0xFF)
                }
            }
        }
        if (totalInk < maxOf(8, minOf(w, h))) return false
        if (highChromaCount * 100 < totalInk * 85) return false

        // Require single uniform accent tint across high-chroma pixels (rejects multicolor emoji).
        val meanR = (sumR / highChromaCount).toInt()
        val meanG = (sumG / highChromaCount).toInt()
        val meanB = (sumB / highChromaCount).toInt()
        var uniformTintCount = 0
        for (y in minY..maxY) {
            val rowBase = (y - minY) * w
            for (x in minX..maxX) {
                if (!mask[rowBase + (x - minX)]) continue
                val c = pixelReader(x, y)
                if (!isHighChromaAccentPixel(c, bgChroma)) continue
                val dist = abs(((c ushr 16) and 0xFF) - meanR) +
                    abs(((c ushr 8) and 0xFF) - meanG) +
                    abs((c and 0xFF) - meanB)
                if (dist <= 96) uniformTintCount++
            }
        }
        if (uniformTintCount * 100 < highChromaCount * 85) return false

        // Require a single connected significant stroke shape (rejects multi-component colored text / symbols).
        val minCompArea = maxOf(3, (totalInk / 24).coerceAtMost(8))
        val visited = BooleanArray(w * h)
        val queue = IntArray(w * h)
        var significantComponents = 0
        for (start in mask.indices) {
            if (!mask[start] || visited[start]) continue
            var head = 0
            var tail = 0
            visited[start] = true
            queue[tail++] = start
            var area = 0
            while (head < tail) {
                val cur = queue[head++]
                area++
                val cx = cur % w
                val cy = cur / w
                for (dy in -1..1) {
                    val ny = cy + dy
                    if (ny !in 0 until h) continue
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = cx + dx
                        if (nx !in 0 until w) continue
                        val nIdx = ny * w + nx
                        if (mask[nIdx] && !visited[nIdx]) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }
            }
            if (area >= minCompArea) {
                significantComponents++
                if (significantComponents > 1) return false
            }
        }
        return significantComponents == 1
    }

    internal data class ProfileTitleIconSplitResult(
        val nameCandidate: ProfileInkStripCandidate,
        val iconBoundsNorm: IntArray,
    )

    internal fun detectProfileTitleIconSplitFromPixels(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
    ): ProfileInkStripCandidate? =
        detectProfileTitleIconCandidateFromPixels(blocks, widthPx, heightPx, pixelReader)?.nameCandidate

    internal fun detectProfileTitleIconCandidateFromPixels(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
    ): ProfileTitleIconSplitResult? {
        if (widthPx < 64 || heightPx < 64) return null
        val primaryTitle = extractUpperProfileTitleBlock(blocks) ?: return null
        val b = primaryTitle.boundsNorm
        if (b.size != 4 || b[2] <= b[0] || b[3] <= b[1]) return null

        fun normXToPx(nx: Int): Int = ((nx.coerceIn(0, 1000) * widthPx) / 1000).coerceIn(0, widthPx - 1)
        fun normYToPx(ny: Int): Int = ((ny.coerceIn(0, 1000) * heightPx) / 1000).coerceIn(0, heightPx - 1)
        fun pxToNormFloor(p: Int, total: Int): Int = ((p * 1000) / total).coerceIn(0, 1000)
        fun pxToNormCeil(p: Int, total: Int): Int = ((p * 1000 + total - 1) / total).coerceIn(0, 1000)

        val titleHNorm = (b[3] - b[1]).coerceIn(10, 80)
        val titleHPx = maxOf(8, ((titleHNorm * heightPx) / 1000).coerceIn(8, heightPx / 4))
        val vPadPx = maxOf(3, titleHPx / 6)

        val nextRowTopNorm = blocks
            .asSequence()
            .filter { it !== primaryTitle && it.boundsNorm.size == 4 && it.boundsNorm[1] >= b[3] - 2 }
            .minOfOrNull { it.boundsNorm[1] }
        val maxBotPxByNext = nextRowTopNorm?.let { maxOf(normYToPx(b[3]) + 2, (normYToPx(b[3]) + normYToPx(it)) / 2) } ?: (heightPx - 1)

        val bandTopPx = (normYToPx(b[1]) - vPadPx).coerceIn(0, heightPx - 2)
        val bandBotPx = minOf(maxBotPxByNext, normYToPx(b[3]) + vPadPx).coerceIn(bandTopPx + 4, heightPx - 1)
        val anchorLeftPx = normXToPx(b[0])
        val leftSlackPx = maxOf(4, (titleHPx * 0.35f).toInt())
        val colScanLeftPx = (anchorLeftPx - leftSlackPx).coerceIn(0, (widthPx - 16).coerceAtLeast(0))
        val maxRightExtendPx = maxOf(titleHPx * 2, 48)
        val scanRightPx = minOf(normXToPx(940), maxOf(normXToPx(b[2]) + maxRightExtendPx, colScanLeftPx + titleHPx * 3))
            .coerceIn(colScanLeftPx + 15, widthPx - 1)

        val (bgRgb, bgLuma) = estimateDominantBgRgb(
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = pixelReader,
            scanLeftPx = colScanLeftPx,
            scanTopPx = bandTopPx,
            scanRightPx = scanRightPx,
            scanBotPx = bandBotPx,
        )
        val bgChroma = pixelChromaAndSat255(bgRgb).first

        // Measure 1px column activity across band with left avatar vertical-continuation barrier.
        val scanW = scanRightPx - colScanLeftPx + 1
        val colHits = IntArray(scanW)
        val topEdge = (bandTopPx - 1).coerceAtLeast(0)
        val topOuter = (bandTopPx - maxOf(3, titleHPx / 4)).coerceAtLeast(0)
        val botEdge = (bandBotPx + 1).coerceAtMost(heightPx - 1)
        val botOuter = (bandBotPx + maxOf(3, titleHPx / 4)).coerceAtMost(heightPx - 1)

        for (i in 0 until scanW) {
            val px = colScanLeftPx + i
            var hits = 0
            for (py in bandTopPx..bandBotPx) {
                if (isInkPixel(pixelReader(px, py), bgRgb, bgLuma)) hits++
            }
            if (hits > 0 && px < anchorLeftPx) {
                val bridgesTop = topOuter < topEdge &&
                    isInkPixel(pixelReader(px, topEdge), bgRgb, bgLuma) &&
                    isInkPixel(pixelReader(px, topOuter), bgRgb, bgLuma)
                val bridgesBot = botOuter > botEdge &&
                    isInkPixel(pixelReader(px, botEdge), bgRgb, bgLuma) &&
                    isInkPixel(pixelReader(px, botOuter), bgRgb, bgLuma)
                if (bridgesTop || bridgesBot) {
                    colHits[i] = -1
                    continue
                }
            }
            colHits[i] = hits
        }

        // Segment horizontal glyph clusters; keep tight intra-glyph gaps together and stop before mega-gaps.
        data class HorizCluster(val startPx: Int, val endPx: Int)
        val intraGlyphGapPx = maxOf(2, (titleHPx * 0.08f).toInt())
        val megaRightGapPx = maxOf(16, (titleHPx * 1.50f).toInt())
        val rawClusters = ArrayList<HorizCluster>()
        var cStart = -1
        var lastInk = -1
        for (i in 0 until scanW) {
            if (colHits[i] < 0) {
                if (cStart >= 0 && lastInk >= cStart) {
                    rawClusters.add(HorizCluster(colScanLeftPx + cStart, colScanLeftPx + lastInk))
                }
                cStart = -1
                lastInk = -1
                continue
            }
            if (colHits[i] > 0) {
                if (cStart < 0) cStart = i
                lastInk = i
            } else if (cStart >= 0 && (i - lastInk) > intraGlyphGapPx) {
                rawClusters.add(HorizCluster(colScanLeftPx + cStart, colScanLeftPx + lastInk))
                cStart = -1
                lastInk = -1
            }
        }
        if (cStart >= 0 && lastInk >= cStart) {
            rawClusters.add(HorizCluster(colScanLeftPx + cStart, colScanLeftPx + lastInk))
        }
        val titleClusters = rawClusters.filter { cl ->
            cl.startPx >= (anchorLeftPx - leftSlackPx) && !(cl.startPx <= colScanLeftPx + 1 && colScanLeftPx == 0)
        }
        if (titleClusters.size < 2) return null

        // Group clusters connected before the trailing icon (stop at any mega gap to far-right icons).
        val contiguous = ArrayList<HorizCluster>()
        contiguous.add(titleClusters.first())
        for (k in 1 until titleClusters.size) {
            val prev = titleClusters[k - 1]
            val cur = titleClusters[k]
            if (cur.startPx - prev.endPx - 1 > megaRightGapPx) break
            contiguous.add(cur)
        }
        if (contiguous.size < 2) return null

        val nameStartPx = contiguous.first().startPx
        val nameEndPx = contiguous[contiguous.lastIndex - 1].endPx
        val iconCluster = contiguous.last()

        // Measure exact tight bounds & neutral chroma ratio for the preceding display-name text span.
        var nameMinX = Int.MAX_VALUE
        var nameMinY = Int.MAX_VALUE
        var nameMaxX = Int.MIN_VALUE
        var nameMaxY = Int.MIN_VALUE
        var nameInkCount = 0
        var nameHighChroma = 0
        for (py in bandTopPx..bandBotPx) {
            for (px in nameStartPx..nameEndPx) {
                val c = pixelReader(px, py)
                if (!isInkPixel(c, bgRgb, bgLuma)) continue
                nameInkCount++
                if (isHighChromaAccentPixel(c, bgChroma)) nameHighChroma++
                if (px < nameMinX) nameMinX = px
                if (px > nameMaxX) nameMaxX = px
                if (py < nameMinY) nameMinY = py
                if (py > nameMaxY) nameMaxY = py
            }
        }
        if (nameMaxX <= nameMinX || nameMaxY <= nameMinY || nameInkCount < 8) return null
        val nameH = nameMaxY - nameMinY + 1
        val nameW = nameMaxX - nameMinX + 1
        if (nameH < 8 || nameW < maxOf(8, (nameH * 0.65f).toInt())) return null
        // Require left display name text to be predominantly neutral/low-chroma.
        if (nameHighChroma * 100 > nameInkCount * 12) return null

        // Measure exact tight bounds for trailing cluster & enforce clean gutter before icon.
        var iconMinX = Int.MAX_VALUE
        var iconMinY = Int.MAX_VALUE
        var iconMaxX = Int.MIN_VALUE
        var iconMaxY = Int.MIN_VALUE
        for (py in bandTopPx..bandBotPx) {
            for (px in iconCluster.startPx..iconCluster.endPx) {
                if (!isInkPixel(pixelReader(px, py), bgRgb, bgLuma)) continue
                if (px < iconMinX) iconMinX = px
                if (px > iconMaxX) iconMaxX = px
                if (py < iconMinY) iconMinY = py
                if (py > iconMaxY) iconMaxY = py
            }
        }
        if (iconMaxX <= iconMinX || iconMaxY <= iconMinY) return null
        val gapPx = iconMinX - nameMaxX - 1
        if (gapPx < maxOf(3, (nameH * 0.12f).toInt()) || gapPx > maxOf(14, (nameH * 1.35f).toInt())) {
            return null
        }

        val iconCy = (iconMinY + iconMaxY) / 2
        val nameCy = (nameMinY + nameMaxY) / 2
        if (abs(iconCy - nameCy) > maxOf(3, (nameH * 0.20f).toInt())) return null

        if (!isCompactUniformAccentDecorativeIcon(
                pixelReader = pixelReader,
                bgRgb = bgRgb,
                bgLuma = bgLuma,
                bgChroma = bgChroma,
                minX = iconMinX,
                minY = iconMinY,
                maxX = iconMaxX,
                maxY = iconMaxY,
                nameH = nameH,
            )
        ) {
            return null
        }

        val tightNorm = clampNormalizedRect(
            pxToNormFloor(nameMinX, widthPx),
            pxToNormFloor(nameMinY, heightPx),
            pxToNormCeil(nameMaxX + 1, widthPx),
            pxToNormCeil(nameMaxY + 1, heightPx),
        ) ?: return null

        val iconBoundsNorm = clampNormalizedRect(
            pxToNormFloor(iconMinX, widthPx),
            pxToNormFloor(iconMinY, heightPx),
            pxToNormCeil(iconMaxX + 1, widthPx),
            pxToNormCeil(iconMaxY + 1, heightPx),
        ) ?: return null

        val gutterWallPx = (iconMinX - maxOf(2, gapPx / 4)).coerceAtLeast(nameMaxX + 1)
        val safeLeftNorm = pxToNormFloor((anchorLeftPx - leftSlackPx).coerceAtLeast(0), widthPx)
        val safeTopNorm = pxToNormFloor(bandTopPx, heightPx)
        val safeRightNorm = pxToNormFloor(gutterWallPx, widthPx).coerceIn(tightNorm[2], 1000)
        val safeBotNorm = pxToNormCeil(bandBotPx + 1, heightPx).coerceIn(tightNorm[3], 1000)
        val safeClamp = clampNormalizedRect(
            minOf(tightNorm[0], safeLeftNorm),
            minOf(tightNorm[1], safeTopNorm),
            safeRightNorm,
            safeBotNorm,
        ) ?: tightNorm

        return ProfileTitleIconSplitResult(
            nameCandidate = ProfileInkStripCandidate(
                tightBoundsNorm = tightNorm,
                safeClampNorm = safeClamp,
            ),
            iconBoundsNorm = iconBoundsNorm,
        )
    }

    private val DECORATIVE_ICON_SINGLE_CHAR_ARTIFACTS = setOf('O', 'o', '0', 'Q', 'q', '&', '♂', '♀')

    // Rejects all generic fuzzy matching (substring, subsequence, punctuation stripping, or arbitrary prefixes/suffixes).
    // High-confidence mismatch is allowed ONLY when primary bounds literally cover almost all of the separated
    // decorative icon (both X & Y axes within rounding tolerance) AND the primary text is (cleanTitle + a single
    // trailing character from the explicit gender-icon artifact set).
    private fun isRecheckedTitleConsistentWithPrimary(
        primaryTitle: OcrLineBlock,
        cleanTitle: String,
        iconBoundsNorm: IntArray,
    ): Boolean {
        val clean = cleanTitle.trim()
        if (clean.isEmpty()) return false
        if (!hasValidHighConfidence(primaryTitle.confidence)) return true
        val primary = primaryTitle.text.trim()
        if (primary == clean) return true

        val p = primaryTitle.boundsNorm
        if (p.size != 4 || iconBoundsNorm.size != 4) return false
        val icW = (iconBoundsNorm[2] - iconBoundsNorm[0]).coerceAtLeast(1)
        val icH = (iconBoundsNorm[3] - iconBoundsNorm[1]).coerceAtLeast(1)
        val interW = (minOf(p[2], iconBoundsNorm[2]) - maxOf(p[0], iconBoundsNorm[0])).coerceAtLeast(0)
        val interH = (minOf(p[3], iconBoundsNorm[3]) - maxOf(p[1], iconBoundsNorm[1])).coerceAtLeast(0)
        val tol = 2
        val primaryCoversIcon = interW >= (icW * 85) / 100 &&
            interH >= (icH * 85) / 100 &&
            p[0] <= iconBoundsNorm[0] + tol &&
            p[2] >= iconBoundsNorm[2] - tol &&
            p[1] <= iconBoundsNorm[1] + tol &&
            p[3] >= iconBoundsNorm[3] - tol
        if (!primaryCoversIcon) return false
        if (!primary.startsWith(clean)) return false
        val suffix = primary.substring(clean.length).trim()
        return suffix.length == 1 && suffix[0] in DECORATIVE_ICON_SINGLE_CHAR_ARTIFACTS
    }

    // Re-read only the icon-free neutral display-name ink box on verified Contact Profile pages
    // when pixels unambiguously prove a compact colored trailing decorative icon.
    internal fun recheckProfileTitle(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        readStrip: (IntArray) -> ProfileStripReadOutcome,
    ): List<OcrLineBlock> {
        if (!shouldRunProfileTitleRecheckAfterSegmentation(blocks)) return blocks
        val primaryTitle = extractUpperProfileTitleBlock(blocks) ?: return blocks
        val iconSplit = detectProfileTitleIconCandidateFromPixels(blocks, widthPx, heightPx, pixelReader)
            ?: return blocks
        val variants = buildSmallProfilePaddingVariants(iconSplit.nameCandidate)
        if (variants.isEmpty()) {
            return blocks.map {
                if (it === primaryTitle) it.copy(profileTitleRecheckState = ProfileTitleRecheckState.RECHECK_FAILED.name) else it
            }
        }

        fun updateTitleState(
            state: ProfileTitleRecheckState,
            cleanTitle: String = "",
        ): List<OcrLineBlock> = blocks.map {
            if (it === primaryTitle) {
                it.copy(
                    recheckedProfileTitle = cleanTitle,
                    profileTitleRecheckState = state.name,
                )
            } else {
                it
            }
        }

        val probedIndices = LinkedHashSet<Int>()
        val seenTitlesAnyConf = LinkedHashSet<String>()
        val agreedReads = ArrayList<Pair<String, Float>>()

        fun parseTitleProbe(res: LocalScreenOcrCapture.SecondaryLineResult?): Boolean {
            if (res == null) return true
            val t = res.text.trim()
            if (t.isEmpty()) return true
            if (hasValidHighConfidence(res.confidence) && ('\n' in t || '\r' in t)) return false
            if (res.confidence.isFinite() && res.confidence > 0.0f && '\n' !in t && '\r' !in t) {
                if (WECHAT_ID_LABEL_PREFIX_REGEX.matches(t) || isOtherNonIdFieldLabel(t)) return false
                seenTitlesAnyConf.add(t)
                if (seenTitlesAnyConf.size > 1) return false
            }
            if (hasValidHighConfidence(res.confidence) && '\n' !in t && '\r' !in t) {
                agreedReads.add(t to res.confidence)
            }
            return true
        }

        probedIndices.add(0)
        val firstOutcome = readStrip(variants[0])
        if (firstOutcome.interrupted) return updateTitleState(ProfileTitleRecheckState.RECHECK_FAILED)
        if (!parseTitleProbe(firstOutcome.result)) return updateTitleState(ProfileTitleRecheckState.TITLE_CONFLICT)

        if (agreedReads.isEmpty()) {
            val retryIdx = minOf(2, variants.lastIndex)
            if (retryIdx > 0 && probedIndices.add(retryIdx)) {
                val retryOutcome = readStrip(variants[retryIdx])
                if (retryOutcome.interrupted) return updateTitleState(ProfileTitleRecheckState.RECHECK_FAILED)
                if (!parseTitleProbe(retryOutcome.result)) return updateTitleState(ProfileTitleRecheckState.TITLE_CONFLICT)
                if (agreedReads.isEmpty()) return updateTitleState(ProfileTitleRecheckState.RECHECK_FAILED)
            } else {
                return updateTitleState(ProfileTitleRecheckState.RECHECK_FAILED)
            }
        }

        for (idx in 1 until variants.size) {
            if (!probedIndices.add(idx)) continue
            val padOutcome = readStrip(variants[idx])
            if (padOutcome.interrupted) return updateTitleState(ProfileTitleRecheckState.RECHECK_FAILED)
            if (!parseTitleProbe(padOutcome.result)) return updateTitleState(ProfileTitleRecheckState.TITLE_CONFLICT)
        }

        val minRequiredAgreements = if (variants.size >= 4) 3 else 2
        if (agreedReads.size < minRequiredAgreements) {
            return updateTitleState(ProfileTitleRecheckState.RECHECK_FAILED)
        }
        val cleanTitle = seenTitlesAnyConf.singleOrNull().orEmpty()
        if (cleanTitle.isEmpty() || !hasValidHighConfidence(agreedReads.minOf { it.second })) {
            return updateTitleState(ProfileTitleRecheckState.RECHECK_FAILED)
        }
        if (!isRecheckedTitleConsistentWithPrimary(primaryTitle, cleanTitle, iconSplit.iconBoundsNorm)) {
            return updateTitleState(ProfileTitleRecheckState.TITLE_CONFLICT)
        }
        return updateTitleState(ProfileTitleRecheckState.CONFIRMED, cleanTitle = cleanTitle)
    }

    internal fun resolveProfileTitleRecheckState(blocks: List<OcrLineBlock>): ProfileTitleRecheckState {
        val raw = blocks.firstOrNull { it.profileTitleRecheckState.isNotEmpty() }?.profileTitleRecheckState.orEmpty()
        return ProfileTitleRecheckState.entries.firstOrNull { it.name == raw }
            ?: ProfileTitleRecheckState.NOT_ATTEMPTED
    }

    internal fun attachMenuRegionRecheckState(
        blocks: List<OcrLineBlock>,
        state: MeMenuRegionRecheckState,
        debugBuild: Boolean = com.touchlink.android.BuildConfig.DEBUG,
        nonMeContextSource: MeNonMeContextSource = MeNonMeContextSource.NONE,
    ): List<OcrLineBlock> {
        if (!debugBuild || blocks.isEmpty()) return blocks
        val out = blocks.toMutableList()
        val sourceName = if (state == MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT) {
            nonMeContextSource.name
        } else {
            ""
        }
        out[0] = out[0].copy(
            menuRegionRecheckState = state.name,
            menuNonMeContextSource = sourceName,
        )
        return out
    }

    private fun hasHighConfMeTabLandmarks(blocks: List<OcrLineBlock>): Boolean =
        blocks.any {
            resolveHighConfidenceLayoutText(it, ME_TAB_EXCLUSIVE_LANDMARKS) != null
        } || blocks.count {
            resolveHighConfidenceLayoutText(it, ME_TAB_LANDMARKS) != null
        } >= 2

    private fun inspectRightSideMeCardOnPixels(
        boundsNorm: IntArray,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
    ): RightSideMeCardPixelCheck {
        if (boundsNorm.size != 4 || widthPx < 64 || heightPx < 64) {
            return RightSideMeCardPixelCheck.SAMPLING_INSUFFICIENT
        }
        val x1 = boundsNorm[0].coerceIn(0, 999)
        val y1 = boundsNorm[1].coerceIn(0, 999)
        val x2 = boundsNorm[2].coerceIn(1, 1000)
        val y2 = boundsNorm[3].coerceIn(1, 1000)
        if (x2 <= x1 || y2 <= y1) return RightSideMeCardPixelCheck.SAMPLING_INSUFFICIENT

        val minY = ((y1 * heightPx) / 1000).coerceIn(0, heightPx - 1)
        val maxY = (((y2 * heightPx) / 1000) - 1).coerceIn(minY, heightPx - 1)
        val midY = ((minY + maxY) / 2).coerceIn(0, heightPx - 1)

        fun readNorm(nx: Int, ny: Int): Int {
            val px = ((nx.coerceIn(0, 999) * widthPx) / 1000).coerceIn(0, widthPx - 1)
            val py = ((ny.coerceIn(0, 999) * heightPx) / 1000).coerceIn(0, heightPx - 1)
            return pixelReader(px, py)
        }

        // Sample strictly outside [x1, x2] and left icon gutter (50..105) so wide text never pollutes rowBg.
        val leftAndGapXs = ArrayList<Int>(8).apply {
            add(16); add(32); add(48)
            if (x1 >= 180) {
                val end = x1 - 16
                for (i in 0 until 5) {
                    add(125 + ((end - 125) * i) / 4)
                }
            } else if (x1 >= 130) {
                add(112)
                add((112 + x1 - 12) / 2)
                add(x1 - 12)
            }
        }.toIntArray()
        val leftGapSamples = IntArray(leftAndGapXs.size) { idx ->
            val px = ((leftAndGapXs[idx].coerceIn(0, 999) * widthPx) / 1000).coerceIn(0, widthPx - 1)
            pixelReader(px, midY)
        }
        val minAgree = maxOf(4, (leftGapSamples.size * 2) / 3)
        var detectedBg: Int? = null
        for (candidate in leftGapSamples) {
            if (leftGapSamples.count { rgbDistance(it, candidate) <= 20 } >= minAgree) {
                detectedBg = candidate
                break
            }
        }
        val rowBgRgb = detectedBg ?: return RightSideMeCardPixelCheck.SAMPLING_INSUFFICIENT
        val leftMarginMatches = listOf(16, 32, 48).count { nx ->
            val px = ((nx * widthPx) / 1000).coerceIn(0, widthPx - 1)
            rgbDistance(pixelReader(px, midY), rowBgRgb) <= 20
        }
        if (leftMarginMatches < 2) return RightSideMeCardPixelCheck.SAMPLING_INSUFFICIENT

        val farRightMatches = listOf(960, 976, 988).count { nx ->
            val px = ((nx * widthPx) / 1000).coerceIn(0, widthPx - 1)
            rgbDistance(pixelReader(px, midY), rowBgRgb) <= 20
        }
        if (farRightMatches < 2) {
            if (x2 >= 940) return RightSideMeCardPixelCheck.SAMPLING_INSUFFICIENT
            val corrStart = (x2 + 12).coerceAtMost(935)
            val corrEnd = 935
            val corrMatches = if (corrEnd > corrStart) {
                (0 until 5).count { i ->
                    val nx = corrStart + ((corrEnd - corrStart) * i) / 4
                    val px = ((nx * widthPx) / 1000).coerceIn(0, widthPx - 1)
                    rgbDistance(pixelReader(px, midY), rowBgRgb) <= 20
                }
            } else {
                0
            }
            val outerEdgeMatch = rgbDistance(readNorm(990, (y1 + y2) / 2), rowBgRgb) <= 20 ||
                rgbDistance(readNorm(995, (y1 + y2) / 2), rowBgRgb) <= 20
            val rightIconVerticalMatch =
                rgbDistance(readNorm(965, (y1 - 10).coerceAtLeast(0)), rowBgRgb) <= 20 &&
                    rgbDistance(readNorm(965, (y2 + 10).coerceAtMost(999)), rowBgRgb) <= 20
            if (corrMatches < 3 || (!outerEdgeMatch && !rightIconVerticalMatch)) {
                return RightSideMeCardPixelCheck.SAMPLING_INSUFFICIENT
            }
        }

        val cy = ((y1 + y2) / 2).coerceIn(0, 999)
        val midNormX = ((x1 + x2) / 2).coerceIn(0, 999)
        val qLeftX = (x1 + (x2 - x1) / 4).coerceIn(x1, x2)
        val qRightX = (x2 - (x2 - x1) / 4).coerceIn(x1, x2)
        val topInkY = (y1 + 2).coerceAtMost(cy)
        val botInkY = (y2 - 2).coerceAtLeast(cy)

        // Probe two rings around the text box (padded 4/6 and tight 2/2) to detect any surrounding container,
        // while tolerating isolated single-side icons/badges/chevrons or thin horizontal row dividers.
        fun solidContrastColor(pts: List<Int>): Int? {
            val diff = pts.filter { rgbDistance(it, rowBgRgb) > 20 }
            if (diff.size < 2) return null
            return diff.firstOrNull { c -> diff.count { rgbDistance(it, c) <= 28 } >= 2 }
        }

        fun isThinHorizontalDivider(edgeY: Int, outsideY: Int, edgeColor: Int): Boolean {
            if (rgbDistance(readNorm(midNormX, outsideY), rowBgRgb) > 20) return false
            if (rgbDistance(readNorm(250, outsideY), rowBgRgb) > 20) return false
            return rgbDistance(readNorm(250, edgeY), edgeColor) <= 28
        }

        for ((offX, offY) in listOf(6 to 4, 2 to 2)) {
            val lx = (x1 - offX).coerceIn(0, 999)
            val rx = (x2 + offX).coerceIn(0, 999)
            val ty = (y1 - offY).coerceIn(0, 999)
            val by = (y2 + offY).coerceIn(0, 999)

            val leftColor = solidContrastColor(listOf(readNorm(lx, topInkY), readNorm(lx, cy), readNorm(lx, botInkY)))
            val rightColor = solidContrastColor(listOf(readNorm(rx, topInkY), readNorm(rx, cy), readNorm(rx, botInkY)))
            var topColor = solidContrastColor(listOf(readNorm(qLeftX, ty), readNorm(midNormX, ty), readNorm(qRightX, ty)))
            var botColor = solidContrastColor(listOf(readNorm(qLeftX, by), readNorm(midNormX, by), readNorm(qRightX, by)))

            if (topColor != null && isThinHorizontalDivider(ty, (y1 - 8).coerceAtLeast(0), topColor)) {
                topColor = null
            }
            if (botColor != null && isThinHorizontalDivider(by, (y2 + 8).coerceAtMost(999), botColor)) {
                botColor = null
            }

            val sideColors = listOfNotNull(leftColor, rightColor, topColor, botColor)
            if (sideColors.size >= 2) {
                for (i in 0 until sideColors.size) {
                    for (j in i + 1 until sideColors.size) {
                        if (rgbDistance(sideColors[i], sideColors[j]) <= 36) {
                            if (isEmbeddedMeRowMediaThumbnailFromPixels(boundsNorm, widthPx, heightPx, pixelReader, rowBgRgb) ||
                                isUnborderedMeRowPlainTextOnPixels(boundsNorm, widthPx, heightPx, pixelReader, rowBgRgb) ||
                                isCompositeMeRowSummaryAndThumbnailOnPixels(boundsNorm, widthPx, heightPx, pixelReader, rowBgRgb)
                            ) {
                                return RightSideMeCardPixelCheck.UNIFORM_CARD
                            }
                            return RightSideMeCardPixelCheck.SUSPECTED_BUBBLE
                        }
                    }
                }
            }
            if (sideColors.size >= 3) {
                for (i in 0 until sideColors.size) {
                    for (j in i + 1 until sideColors.size) {
                        if (rgbDistance(sideColors[i], sideColors[j]) <= 72) {
                            if (isEmbeddedMeRowMediaThumbnailFromPixels(boundsNorm, widthPx, heightPx, pixelReader, rowBgRgb) ||
                                isUnborderedMeRowPlainTextOnPixels(boundsNorm, widthPx, heightPx, pixelReader, rowBgRgb) ||
                                isCompositeMeRowSummaryAndThumbnailOnPixels(boundsNorm, widthPx, heightPx, pixelReader, rowBgRgb)
                            ) {
                                return RightSideMeCardPixelCheck.UNIFORM_CARD
                            }
                            return RightSideMeCardPixelCheck.SUSPECTED_BUBBLE
                        }
                    }
                }
            }
        }

        return RightSideMeCardPixelCheck.UNIFORM_CARD
    }

    internal fun isEmbeddedMeRowMediaThumbnailFromPixels(
        boundsNorm: IntArray,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        precomputedRowBgRgb: Int? = null,
    ): Boolean {
        if (boundsNorm.size != 4 || widthPx < 200 || heightPx < 300) return false
        val x1 = boundsNorm[0]
        val y1 = boundsNorm[1]
        val x2 = boundsNorm[2]
        val y2 = boundsNorm[3]
        if (x1 !in 660..924 || x2 !in (x1 + 8)..938 || y1 !in 235..855 || y2 !in (y1 + 2)..868) return false
        if ((x2 - x1) > 165 || (y2 - y1) > 76) return false

        fun readClampedPx(px: Int, py: Int): Int =
            pixelReader(px.coerceIn(0, widthPx - 1), py.coerceIn(0, heightPx - 1))

        fun readNorm(nx: Int, ny: Int): Int {
            val px = ((nx.coerceIn(0, 999) * widthPx) / 1000).coerceIn(0, widthPx - 1)
            val py = ((ny.coerceIn(0, 999) * heightPx) / 1000).coerceIn(0, heightPx - 1)
            return pixelReader(px, py)
        }

        val cy = ((y1 + y2) / 2).coerceIn(0, 999)
        val rowBgRgb = precomputedRowBgRgb ?: run {
            val leftSamples = listOf(readNorm(16, cy), readNorm(32, cy), readNorm(48, cy))
            leftSamples.firstOrNull { cand -> leftSamples.count { rgbDistance(it, cand) <= 20 } >= 2 }
        } ?: return false
        if (listOf(16, 32, 48).count { rgbDistance(readNorm(it, cy), rowBgRgb) <= 20 } < 2) return false
        if (listOf(972, 982, 990).count { rgbDistance(readNorm(it, cy), rowBgRgb) <= 20 } < 2) return false

        val initLxPx = ((x1 * widthPx) / 1000).coerceIn(0, widthPx - 1)
        val initRxPx = ((x2 * widthPx) / 1000).coerceIn(initLxPx + 1, widthPx - 1)
        val initTyPx = ((y1 * heightPx) / 1000).coerceIn(0, heightPx - 1)
        val initByPx = ((y2 * heightPx) / 1000).coerceIn(initTyPx + 1, heightPx - 1)
        var lxPx = initLxPx
        var rxPx = initRxPx
        var tyPx = initTyPx
        var byPx = initByPx

        val minLxPx = ((655 * widthPx) / 1000).coerceIn(0, widthPx - 1)
        val maxRxPx = ((936 * widthPx) / 1000).coerceIn(minLxPx + 1, widthPx - 1)
        val maxVertExpandPx = maxOf(64, (72 * heightPx) / 1000)
        val minTyPx = maxOf((215 * heightPx) / 1000, initTyPx - maxVertExpandPx).coerceIn(0, heightPx - 1)
        val maxByPx = minOf((872 * heightPx) / 1000, initByPx + maxVertExpandPx).coerceIn(minTyPx + 1, heightPx - 1)
        val padYPx = maxOf(16, (12 * heightPx) / 1000)
        val maxHorizGapPx = maxOf(4, (4 * widthPx) / 1000)
        val maxVertGapPx = maxOf(24, (20 * heightPx) / 1000)
        val dividerCheckPxs = intArrayOf(
            ((180 * widthPx) / 1000).coerceIn(0, widthPx - 1),
            ((290 * widthPx) / 1000).coerceIn(0, widthPx - 1),
            ((400 * widthPx) / 1000).coerceIn(0, widthPx - 1),
            ((510 * widthPx) / 1000).coerceIn(0, widthPx - 1),
            ((965 * widthPx) / 1000).coerceIn(0, widthPx - 1),
        )
        val divOutsideStepPx = maxOf(3, (4 * heightPx) / 1000)

        fun isThinHorizontalDividerRow(py: Int, probePx: Int): Boolean {
            val cProbe = readClampedPx(probePx, py)
            if (rgbDistance(cProbe, rowBgRgb) <= 20) return false
            var spanMatches = 0
            for (refPx in dividerCheckPxs) {
                val cRef = readClampedPx(refPx, py)
                if (rgbDistance(cRef, cProbe) <= 24 &&
                    rgbDistance(readClampedPx(refPx, py - divOutsideStepPx), rowBgRgb) <= 20 &&
                    rgbDistance(readClampedPx(refPx, py + divOutsideStepPx), rowBgRgb) <= 20
                ) {
                    spanMatches++
                }
            }
            return spanMatches >= 4
        }

        fun columnHasThumbContent(px: Int, yLo: Int, yHi: Int): Boolean {
            var hits = 0
            var py = yLo
            while (py <= yHi) {
                if (rgbDistance(readClampedPx(px, py), rowBgRgb) > 20 && !isThinHorizontalDividerRow(py, px)) {
                    hits++
                    if (hits >= 2) return true
                }
                py++
            }
            return false
        }

        fun rowHasThumbContent(py: Int, xLo: Int, xHi: Int): Boolean {
            var hits = 0
            var px = xLo
            while (px <= xHi) {
                if (rgbDistance(readClampedPx(px, py), rowBgRgb) > 20) {
                    hits++
                    if (hits >= 2) return true
                }
                px += 2
            }
            return false
        }

        fun expandHorizontal(yLo: Int, yHi: Int) {
            var gapL = 0
            var pxL = lxPx - 1
            while (pxL > minLxPx) {
                if (columnHasThumbContent(pxL, yLo, yHi)) {
                    lxPx = pxL
                    gapL = 0
                } else {
                    gapL++
                    if (gapL > maxHorizGapPx) break
                }
                pxL--
            }
            var gapR = 0
            var pxR = rxPx + 1
            while (pxR < maxRxPx) {
                if (columnHasThumbContent(pxR, yLo, yHi)) {
                    rxPx = pxR
                    gapR = 0
                } else {
                    gapR++
                    if (gapR > maxHorizGapPx) break
                }
                pxR++
            }
        }

        fun expandVertical(xLo: Int, xHi: Int) {
            val midProbePx = (xLo + xHi) / 2
            var gapU = 0
            var pyU = tyPx - 1
            while (pyU > minTyPx) {
                if (isThinHorizontalDividerRow(pyU, midProbePx)) break
                if (rowHasThumbContent(pyU, xLo, xHi)) {
                    tyPx = pyU
                    gapU = 0
                } else {
                    gapU++
                    if (gapU > maxVertGapPx) break
                }
                pyU--
            }
            var gapD = 0
            var pyD = byPx + 1
            while (pyD < maxByPx) {
                if (isThinHorizontalDividerRow(pyD, midProbePx)) break
                if (rowHasThumbContent(pyD, xLo, xHi)) {
                    byPx = pyD
                    gapD = 0
                } else {
                    gapD++
                    if (gapD > maxVertGapPx) break
                }
                pyD++
            }
        }

        val yPadLo = maxOf(minTyPx, initTyPx - padYPx)
        val yPadHi = minOf(maxByPx, initByPx + padYPx)
        expandHorizontal(yPadLo, yPadHi)
        expandVertical(lxPx, rxPx)
        expandHorizontal(minOf(tyPx, yPadLo), maxOf(byPx, yPadHi))
        expandVertical(lxPx, rxPx)
        if (lxPx <= minLxPx || rxPx >= maxRxPx || tyPx <= minTyPx || byPx >= maxByPx) return false

        val cwPx = rxPx - lxPx + 1
        val chPx = byPx - tyPx + 1
        val maxSidePx = maxOf(144, (widthPx * 135) / 1000)
        if (cwPx !in 36..maxSidePx || chPx !in 36..maxSidePx) return false
        val aspect = cwPx.toFloat() / chPx.toFloat()
        if (aspect !in 0.70f..2.15f) return false

        // Evaluate left menu icon, left menu title, pre-chevron gap, and right chevron around the thumbnail's
        // vertical midpoint (rowMidY), since caption text inside a square thumbnail often sits near its bottom edge.
        val rowMidY = ((((tyPx + byPx) / 2) * 1000) / heightPx).coerceIn(0, 999)
        if (listOf(16, 32, 48).count { rgbDistance(readNorm(it, rowMidY), rowBgRgb) <= 20 } < 2) return false
        if (listOf(972, 982, 990).count { rgbDistance(readNorm(it, rowMidY), rowBgRgb) <= 20 } < 2) return false

        var iconHits = 0
        for (nx in 58..104 step 4) {
            for (ny in (rowMidY - 12).coerceAtLeast(0)..(rowMidY + 12).coerceAtMost(999) step 4) {
                if (rgbDistance(readNorm(nx, ny), rowBgRgb) > 25) {
                    iconHits++
                    if (iconHits >= 2) break
                }
            }
            if (iconHits >= 2) break
        }
        if (iconHits < 2) return false

        var titleHits = 0
        for (nx in 128..275 step 4) {
            for (ny in (rowMidY - 10).coerceAtLeast(0)..(rowMidY + 10).coerceAtMost(999) step 4) {
                if (rgbDistance(readNorm(nx, ny), rowBgRgb) > 36) {
                    titleHits++
                    if (titleHits >= 2) break
                }
            }
            if (titleHits >= 2) break
        }
        if (titleHits < 2) return false

        val rxNorm = ((rxPx * 1000) / widthPx).coerceIn(0, 999)
        val gapBeforeChevronStart = (rxNorm + 2).coerceAtMost(940)
        if (!(gapBeforeChevronStart..945).any { nx -> rgbDistance(readNorm(nx, rowMidY), rowBgRgb) <= 18 }) return false
        val chevronStartNorm = maxOf(924, rxNorm + 3)
        var sawChevron = false
        for (ny in (rowMidY - 8).coerceAtLeast(0)..(rowMidY + 8).coerceAtMost(999) step 4) {
            if ((chevronStartNorm..966 step 2).any { nx -> rgbDistance(readNorm(nx, ny), rowBgRgb) > 20 }) {
                sawChevron = true
                break
            }
        }
        if (!sawChevron) return false

        val marginStepPx = maxOf(4, (4 * heightPx) / 1000)
        val abovePy = (tyPx - marginStepPx).coerceAtLeast(0)
        val belowPy = (byPx + marginStepPx).coerceAtMost(heightPx - 1)
        var aboveMatches = 0
        var belowMatches = 0
        for (k in 0..6) {
            val px = lxPx + ((rxPx - lxPx) * k) / 6
            if (rgbDistance(readClampedPx(px, abovePy), rowBgRgb) <= 20) aboveMatches++
            if (rgbDistance(readClampedPx(px, belowPy), rowBgRgb) <= 20) belowMatches++
        }
        if (aboveMatches < 5 || belowMatches < 5) return false

        // 1) Reject flat-colored container padding rims (e.g. green/gray/red chat bubbles or pills).
        val insetOut = minOf(4, minOf(cwPx, chPx) / 8).coerceAtLeast(2)
        val xLo = lxPx + insetOut
        val xHi = rxPx - insetOut
        val yLo = tyPx + insetOut
        val yHi = byPx - insetOut
        if (xHi <= xLo + 4 || yHi <= yLo + 4) return false
        val stepX = maxOf(1, (xHi - xLo) / 16)
        val stepY = maxOf(1, (yHi - yLo) / 16)
        val outerRim = ArrayList<Int>(72)
        var px = xLo
        while (px <= xHi) {
            outerRim.add(readClampedPx(px, yLo))
            outerRim.add(readClampedPx(px, yHi))
            px += stepX
        }
        var py = yLo + stepY
        while (py < yHi) {
            outerRim.add(readClampedPx(xLo, py))
            outerRim.add(readClampedPx(xHi, py))
            py += stepY
        }
        if (outerRim.size < 12) return false
        val outerNonBg = outerRim.filter { rgbDistance(it, rowBgRgb) > 24 }
        if (outerNonBg.size * 100 >= outerRim.size * 65) {
            var maxFlat = 0
            for (ref in outerNonBg) {
                val agree = outerNonBg.count { rgbDistance(it, ref) <= 24 }
                if (agree > maxFlat) maxFlat = agree
            }
            if (maxFlat * 100 >= outerNonBg.size * 80) return false
        }

        // 2) Sample 9x9 interior grid (strictly inside any thin border frame) + mid-ring to verify multi-tone
        //    image/poster content while rejecting sparse text boxes and bordered flat-colored fills.
        val insetGrid = maxOf(insetOut + 2, minOf(cwPx, chPx) / 10)
        val gxLo = lxPx + insetGrid
        val gxHi = rxPx - insetGrid
        val gyLo = tyPx + insetGrid
        val gyHi = byPx - insetGrid
        if (gxHi <= gxLo + 4 || gyHi <= gyLo + 4) return false
        val captionPadPx = 2
        val capLx = initLxPx - captionPadPx
        val capRx = initRxPx + captionPadPx
        val capTy = initTyPx - captionPadPx
        val capBy = initByPx + captionPadPx
        val samples = ArrayList<Int>(136)
        val nonCaptionNonBg = ArrayList<Int>(112)
        fun recordSample(sx: Int, sy: Int) {
            val c = readClampedPx(sx, sy)
            samples.add(c)
            val inCaptionBox = sx in capLx..capRx && sy in capTy..capBy
            if (!inCaptionBox && rgbDistance(c, rowBgRgb) > 24) {
                nonCaptionNonBg.add(c)
            }
        }
        for (gy in 0..8) {
            val sy = gyLo + ((gyHi - gyLo) * gy) / 8
            for (gx in 0..8) {
                val sx = gxLo + ((gxHi - gxLo) * gx) / 8
                recordSample(sx, sy)
            }
        }
        val insetMid = maxOf(insetGrid + 2, minOf(cwPx, chPx) / 6)
        val mxLo = lxPx + insetMid
        val mxHi = rxPx - insetMid
        val myLo = tyPx + insetMid
        val myHi = byPx - insetMid
        if (mxHi > mxLo + 4 && myHi > myLo + 4) {
            val mStepX = maxOf(1, (mxHi - mxLo) / 12)
            val mStepY = maxOf(1, (myHi - myLo) / 12)
            var mpx = mxLo
            while (mpx <= mxHi) {
                recordSample(mpx, myLo)
                recordSample(mpx, myHi)
                mpx += mStepX
            }
            var mpy = myLo + mStepY
            while (mpy < myHi) {
                recordSample(mxLo, mpy)
                recordSample(mxHi, mpy)
                mpy += mStepY
            }
        }
        val nonBg = samples.filter { rgbDistance(it, rowBgRgb) > 24 }
        if (nonBg.size * 100 < samples.size * 20) return false
        var maxNonBgAgree = 0
        for (ref in nonBg) {
            val agree = nonBg.count { rgbDistance(it, ref) <= 24 }
            if (agree > maxNonBgAgree) maxNonBgAgree = agree
        }
        if (maxNonBgAgree * 100 >= nonBg.size * 92) return false
        fun countDistinctToneClusters(pool: List<Int>): Int {
            val found = ArrayList<Int>(8)
            for (cand in pool) {
                if (found.all { cl -> rgbDistance(cand, cl) > 24 }) {
                    if (pool.count { c -> rgbDistance(c, cand) <= 18 } >= 2) {
                        found.add(cand)
                    }
                }
            }
            return found.size
        }
        if (countDistinctToneClusters(nonBg) < 3) return false
        if (nonCaptionNonBg.size < 6) return false
        return countDistinctToneClusters(nonCaptionNonBg) >= 2
    }

    internal fun isUnborderedMeRowPlainTextOnPixels(
        boundsNorm: IntArray,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        precomputedRowBgRgb: Int? = null,
    ): Boolean {
        if (boundsNorm.size != 4 || widthPx < 200 || heightPx < 300) return false
        val x1 = boundsNorm[0]
        val y1 = boundsNorm[1]
        val x2 = boundsNorm[2]
        val y2 = boundsNorm[3]
        if (x1 !in 280..905 || x2 !in (x1 + 16)..940 || y1 !in 235..855 || y2 !in (y1 + 3)..868) return false
        if ((y2 - y1) > 68) return false

        fun readClampedPx(px: Int, py: Int): Int =
            pixelReader(px.coerceIn(0, widthPx - 1), py.coerceIn(0, heightPx - 1))

        fun readNorm(nx: Int, ny: Int): Int {
            val px = ((nx.coerceIn(0, 999) * widthPx) / 1000).coerceIn(0, widthPx - 1)
            val py = ((ny.coerceIn(0, 999) * heightPx) / 1000).coerceIn(0, heightPx - 1)
            return pixelReader(px, py)
        }

        val cy = ((y1 + y2) / 2).coerceIn(0, 999)
        val rowBgRgb = precomputedRowBgRgb ?: run {
            val leftSamples = listOf(readNorm(16, cy), readNorm(32, cy), readNorm(48, cy))
            leftSamples.firstOrNull { cand -> leftSamples.count { rgbDistance(it, cand) <= 20 } >= 2 }
        } ?: return false

        if (listOf(16, 32, 48).count { rgbDistance(readNorm(it, cy), rowBgRgb) <= 20 } < 2) return false
        if (listOf(972, 982, 990).count { rgbDistance(readNorm(it, cy), rowBgRgb) <= 20 } < 2) return false

        // Require full-width Me-tab menu row structural landmarks (left icon, left title, right chevron)
        // within +/-22 norm units of cy so 2-line stacked right-side summaries reach the row midpoint,
        // while blank/flat canvases and chat screens without Me-row structure fail closed.
        var iconHits = 0
        for (nx in 58..104 step 4) {
            for (ny in (cy - 22).coerceAtLeast(0)..(cy + 22).coerceAtMost(999) step 4) {
                if (rgbDistance(readNorm(nx, ny), rowBgRgb) > 25) {
                    iconHits++
                    if (iconHits >= 2) break
                }
            }
            if (iconHits >= 2) break
        }
        if (iconHits < 2) return false

        var titleHits = 0
        for (nx in 128..275 step 4) {
            for (ny in (cy - 20).coerceAtLeast(0)..(cy + 20).coerceAtMost(999) step 4) {
                if (rgbDistance(readNorm(nx, ny), rowBgRgb) > 36) {
                    titleHits++
                    if (titleHits >= 2) break
                }
            }
            if (titleHits >= 2) break
        }
        if (titleHits < 2) return false

        var sawChevron = false
        for (ny in (cy - 18).coerceAtLeast(0)..(cy + 18).coerceAtMost(999) step 3) {
            if ((924..965 step 2).any { nx -> rgbDistance(readNorm(nx, ny), rowBgRgb) > 20 }) {
                sawChevron = true
                break
            }
        }
        if (!sawChevron) return false

        val lxPx = ((x1 * widthPx) / 1000).coerceIn(0, widthPx - 1)
        val rxPx = ((x2 * widthPx) / 1000).coerceIn(lxPx + 1, widthPx - 1)
        val tyPx = ((y1 * heightPx) / 1000).coerceIn(0, heightPx - 1)
        val byPx = ((y2 * heightPx) / 1000).coerceIn(tyPx + 1, heightPx - 1)
        val cwPx = rxPx - lxPx + 1
        val chPx = byPx - tyPx + 1
        if (cwPx < 16 || chPx < 7) return false

        // 1) Interior background check (17x7 grid): plain text strokes drawn directly on rowBgRgb leave >= 35%
        //    of interior pixels at rowBgRgb, rejecting all solid-filled bubbles, gray chips, and colored pills.
        var totalInterior = 0
        var bgInterior = 0
        var inkInterior = 0
        for (gy in 0..6) {
            val py = tyPx + ((byPx - tyPx) * gy) / 6
            for (gx in 0..16) {
                val px = lxPx + ((rxPx - lxPx) * gx) / 16
                totalInterior++
                if (rgbDistance(readClampedPx(px, py), rowBgRgb) <= 20) {
                    bgInterior++
                } else {
                    inkInterior++
                }
            }
        }
        if (bgInterior * 100 < totalInterior * 35 || inkInterior < 3) return false

        // 2) Reject hollow/outlined boxes or rounded border pills (even 1px thin borders) drawn on rowBgRgb.
        val dividerCheckPxs = intArrayOf(
            ((180 * widthPx) / 1000).coerceIn(0, widthPx - 1),
            ((290 * widthPx) / 1000).coerceIn(0, widthPx - 1),
            ((400 * widthPx) / 1000).coerceIn(0, widthPx - 1),
            ((510 * widthPx) / 1000).coerceIn(0, widthPx - 1),
            ((965 * widthPx) / 1000).coerceIn(0, widthPx - 1),
        )
        val divOutsideStepPx = maxOf(3, (4 * heightPx) / 1000)
        fun isFullWidthMenuDivider(py: Int, refColor: Int): Boolean {
            if (rgbDistance(refColor, rowBgRgb) <= 20) return false
            var spanMatches = 0
            for (refPx in dividerCheckPxs) {
                if (rgbDistance(readClampedPx(refPx, py), refColor) <= 24 &&
                    rgbDistance(readClampedPx(refPx, py - divOutsideStepPx), rowBgRgb) <= 20 &&
                    rgbDistance(readClampedPx(refPx, py + divOutsideStepPx), rowBgRgb) <= 20
                ) {
                    spanMatches++
                }
            }
            return spanMatches >= 4
        }

        val straightInsetPx = minOf(cwPx / 3, maxOf(cwPx / 6, (chPx + 1) / 2))
        val innerLx = lxPx + straightInsetPx
        val innerRx = (rxPx - straightInsetPx).coerceAtLeast(innerLx + 6)
        val innerTy = tyPx + chPx / 6
        val innerBy = (byPx - chPx / 6).coerceAtLeast(innerTy + 4)
        val padBorderY = maxOf(24, (18 * heightPx) / 1000)
        val padBorderX = maxOf(28, (26 * widthPx) / 1000)
        val flankStepPx = maxOf(4, (2 * heightPx) / 1000)

        fun rowBgRatioAcrossSpan(py: Int, xLoSpan: Int, xHiSpan: Int): Int {
            val clampedPy = py.coerceIn(0, heightPx - 1)
            var bgHits = 0
            for (k in 0..20) {
                val px = xLoSpan + ((xHiSpan - xLoSpan) * k) / 20
                if (rgbDistance(readClampedPx(px, clampedPy), rowBgRgb) <= 20) bgHits++
            }
            return bgHits
        }

        fun detectIsolatedHorizBorderColor(yStart: Int, yEnd: Int, outerDir: Int): Int? {
            if (innerRx - innerLx < 6) return null
            val lo = yStart.coerceIn(1, (heightPx - 2).coerceAtLeast(1))
            val hi = yEnd.coerceIn(lo, (heightPx - 2).coerceAtLeast(lo))
            val spanLen = innerRx - innerLx + 1
            val maxAllowedBg = spanLen - ((spanLen * 92 + 99) / 100)
            val midSpanX = (innerLx + innerRx) / 2
            for (py in lo..hi) {
                var nonBgCount = 0
                var bgCount = 0
                var firstNonBg = 0
                var curBgGap = 0
                var maxBgGap = 0
                var abortedRow = false
                for (px in innerLx..innerRx) {
                    // Allow 0..2px arch drop toward text interior so curved semicircle capsule crowns stay contiguous.
                    var hitColor = 0
                    var matched = false
                    for (archDrop in 0..2) {
                        val c = readClampedPx(px, py - outerDir * archDrop)
                        if (rgbDistance(c, rowBgRgb) > 20) {
                            hitColor = c
                            matched = true
                            break
                        }
                    }
                    if (matched) {
                        if (nonBgCount == 0) firstNonBg = hitColor
                        nonBgCount++
                        curBgGap = 0
                    } else {
                        bgCount++
                        curBgGap++
                        if (curBgGap > maxBgGap) maxBgGap = curBgGap
                        // Early-exit: drawn pill/card borders have >=92% coverage and no >=2px kerning gaps.
                        if (curBgGap > 1 || bgCount > maxAllowedBg) {
                            abortedRow = true
                            break
                        }
                    }
                }
                if (!abortedRow && nonBgCount * 100 >= spanLen * 92 && maxBgGap <= 1) {
                    var agree = 0
                    for (px in innerLx..innerRx) {
                        val hasMatchingArch = (0..2).any { archDrop ->
                            rgbDistance(readClampedPx(px, py - outerDir * archDrop), firstNonBg) <= 26
                        }
                        if (hasMatchingArch) agree++
                    }
                    val hitsFullWidthDivider = (0..2).any { archDrop ->
                        val rowY = py - outerDir * archDrop
                        isFullWidthMenuDivider(rowY, firstNonBg) ||
                            isFullWidthMenuDivider(rowY, readClampedPx(midSpanX, rowY))
                    }
                    if (agree * 100 >= spanLen * 90 && !hitsFullWidthDivider) {
                        val outerFlankOk = rowBgRatioAcrossSpan(py + outerDir * flankStepPx, innerLx, innerRx) >= 12
                        val innerFlankOk = (1..(flankStepPx + 6)).any { d ->
                            rowBgRatioAcrossSpan(py - outerDir * d, innerLx, innerRx) >= 10
                        }
                        if (outerFlankOk && innerFlankOk) {
                            return firstNonBg
                        }
                    }
                }
            }
            return null
        }

        fun detectThinSideBorderOrCapsuleArcColor(xStart: Int, xEnd: Int, outerDir: Int): Int? {
            if (xEnd < xStart) return null
            val lo = xStart.coerceIn(0, widthPx - 1)
            val hi = xEnd.coerceIn(lo, widthPx - 1)
            val outerStep = maxOf(5, (6 * widthPx) / 1000) * outerDir
            val extStep = maxOf(4, (3 * heightPx) / 1000)
            val sampleYs = IntArray(13) { k -> tyPx + ((byPx - tyPx) * k) / 12 }
            // Track a thin 1px..4px vertical or smoothly curved capsule side wall strictly outside [lxPx..rxPx]
            // where outer side is rowBgRgb, inner side reaches hollow rowBgRgb padding within 1..6px, and the arc
            // continues vertically past [tyPx..byPx] on at least one end (distinguishing capsule walls from clipped glyphs).
            for (seedX in lo..hi) {
                val seedC = readClampedPx(seedX, sampleYs[6])
                if (rgbDistance(seedC, rowBgRgb) <= 20) continue
                if (rgbDistance(readClampedPx(seedX + outerStep, sampleYs[6]), rowBgRgb) > 20) continue
                var validRows = 1
                var innerBgRows = if ((1..6).any { d -> rgbDistance(readClampedPx(seedX - outerDir * d, sampleYs[6]), rowBgRgb) <= 20 }) 1 else 0
                fun walkFromCenter(indices: IntProgression): Int {
                    var prevX = seedX
                    for (k in indices) {
                        val py = sampleYs[k]
                        var bestX = -1
                        for (candX in maxOf(lo, prevX - 4)..minOf(hi, prevX + 4)) {
                            val c = readClampedPx(candX, py)
                            if (rgbDistance(c, seedC) <= 24 &&
                                rgbDistance(readClampedPx(candX + outerStep, py), rowBgRgb) <= 20
                            ) {
                                bestX = candX
                                break
                            }
                        }
                        if (bestX >= 0) {
                            validRows++
                            if ((1..6).any { d -> rgbDistance(readClampedPx(bestX - outerDir * d, py), rowBgRgb) <= 20 }) {
                                innerBgRows++
                            }
                            prevX = bestX
                        }
                    }
                    return prevX
                }
                val topEdgeX = walkFromCenter(5 downTo 0)
                val botEdgeX = walkFromCenter(7..12)
                if (validRows >= 10 && innerBgRows >= 8) {
                    fun hasVerticalContinuation(edgeX: Int, pyExt: Int): Boolean {
                        if (pyExt !in 0 until heightPx) return false
                        for (candX in maxOf(0, edgeX - 5)..minOf(widthPx - 1, edgeX + 5)) {
                            val c = readClampedPx(candX, pyExt)
                            if (rgbDistance(c, seedC) <= 24 &&
                                !isFullWidthMenuDivider(pyExt, c) &&
                                rgbDistance(readClampedPx(candX + outerStep, pyExt), rowBgRgb) <= 20
                            ) {
                                return true
                            }
                        }
                        return false
                    }
                    if (hasVerticalContinuation(topEdgeX, tyPx - extStep) ||
                        hasVerticalContinuation(botEdgeX, byPx + extStep)
                    ) {
                        return seedC
                    }
                }
            }
            return null
        }

        val topBorderColor = detectIsolatedHorizBorderColor(tyPx - padBorderY, tyPx + 1, outerDir = -1)
        val botBorderColor = detectIsolatedHorizBorderColor(byPx - 1, byPx + padBorderY, outerDir = 1)
        if (topBorderColor != null || botBorderColor != null) {
            return false
        }
        val leftWallColor = detectThinSideBorderOrCapsuleArcColor(lxPx - padBorderX, lxPx - 1, outerDir = -1)
        val rightWallColor = detectThinSideBorderOrCapsuleArcColor(rxPx + 1, rxPx + padBorderX, outerDir = 1)
        if (leftWallColor != null && rightWallColor != null && rgbDistance(leftWallColor, rightWallColor) <= 36) {
            return false
        }

        // 3) Require open horizontal rowBgRgb clearance both above and below the text (allowing a sibling line
        //    of a 2-line Me-row summary) before reaching any full-width horizontal menu divider or container border.
        val maxClearancePx = maxOf(54, (46 * heightPx) / 1000)
        fun hasOpenRowBgClearance(startPy: Int, dir: Int): Boolean {
            val midProbePx = (lxPx + rxPx) / 2
            var steps = 1
            while (steps <= maxClearancePx) {
                val py = startPy + steps * dir
                if (py !in 0 until heightPx) break
                val cMid = readClampedPx(midProbePx, py)
                if (isFullWidthMenuDivider(py, cMid)) break
                if (detectIsolatedHorizBorderColor(py, py, outerDir = dir) != null) break
                var bgCols = 0
                for (k in 0..20) {
                    val px = lxPx + ((rxPx - lxPx) * k) / 20
                    if (rgbDistance(readClampedPx(px, py), rowBgRgb) <= 20) bgCols++
                }
                if (bgCols >= 17) return true
                steps++
            }
            return false
        }
        if (!hasOpenRowBgClearance(tyPx, dir = -1) || !hasOpenRowBgClearance(byPx, dir = 1)) {
            return false
        }
        return true
    }

    internal fun isCompositeMeRowSummaryAndThumbnailOnPixels(
        boundsNorm: IntArray,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        precomputedRowBgRgb: Int? = null,
    ): Boolean {
        if (boundsNorm.size != 4 || widthPx < 200 || heightPx < 300) return false
        val x1 = boundsNorm[0]
        val y1 = boundsNorm[1]
        val x2 = boundsNorm[2]
        val y2 = boundsNorm[3]
        if (x1 !in 280..755 || x2 !in 740..938 || (x2 - x1) < 90 || y1 !in 235..855 || y2 !in (y1 + 3)..868) {
            return false
        }
        val cy = ((y1 + y2) / 2).coerceIn(0, 999)
        val cyPx = ((cy * heightPx) / 1000).coerceIn(0, heightPx - 1)
        val rowBgRgb = precomputedRowBgRgb ?: run {
            val leftSamples = listOf(16, 32, 48).map { nx ->
                pixelReader(((nx * widthPx) / 1000).coerceIn(0, widthPx - 1), cyPx)
            }
            leftSamples.firstOrNull { cand -> leftSamples.count { rgbDistance(it, cand) <= 20 } >= 2 }
        } ?: return false
        val yLoPx = ((y1 * heightPx) / 1000).coerceIn(0, heightPx - 1)
        val yHiPx = ((y2 * heightPx) / 1000).coerceIn(yLoPx + 1, heightPx - 1)
        val splitLo = maxOf(x1 + 18, 658, x2 - 167)
        val splitHi = minOf(x2 - 10, 885)
        if (splitHi < splitLo) return false
        for (splitNormX in splitLo..splitHi step 2) {
            val spx = ((splitNormX * widthPx) / 1000).coerceIn(0, widthPx - 1)
            var totalY = 0
            var bgY = 0
            var py = yLoPx
            while (py <= yHiPx) {
                totalY++
                if (rgbDistance(pixelReader(spx, py), rowBgRgb) <= 20) bgY++
                py += 2
            }
            if (totalY > 0 && bgY * 100 >= totalY * 85) {
                val leftTextBounds = intArrayOf(x1, y1, splitNormX - 2, y2)
                val rightThumbBounds = intArrayOf(splitNormX + 2, y1, x2, y2)
                if (isEmbeddedMeRowMediaThumbnailFromPixels(rightThumbBounds, widthPx, heightPx, pixelReader, rowBgRgb) &&
                    isUnborderedMeRowPlainTextOnPixels(leftTextBounds, widthPx, heightPx, pixelReader, rowBgRgb)
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun isRightSideMeCardTextOnPixels(
        boundsNorm: IntArray,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
    ): Boolean = inspectRightSideMeCardOnPixels(boundsNorm, widthPx, heightPx, pixelReader) ==
        RightSideMeCardPixelCheck.UNIFORM_CARD

    private fun classifyMeNonCandidateContextSkipDecision(
        blocks: List<OcrLineBlock>,
        widthPx: Int = 0,
        heightPx: Int = 0,
        pixelReader: ((px: Int, py: Int) -> Int)? = null,
    ): MeMenuSkipDecision? {
        if (blocks.isEmpty()) return MeMenuSkipDecision(MeMenuRegionRecheckState.NOT_RUN)
        if (detectOcrContextBlock(blocks) != null) {
            return MeMenuSkipDecision(
                MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT,
                MeNonMeContextSource.CONTEXT_BLOCK,
            )
        }
        if (blocks.any { it.hasBubbleContainerProof }) {
            return MeMenuSkipDecision(
                MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT,
                MeNonMeContextSource.REAL_BUBBLE,
            )
        }
        if (hasChatContextOcr(blocks)) {
            return MeMenuSkipDecision(
                MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT,
                MeNonMeContextSource.CHAT_CONTEXT,
            )
        }
        if (isProfileCandidateLayout(blocks)) {
            return MeMenuSkipDecision(MeMenuRegionRecheckState.SKIPPED_PROFILE_CONTEXT)
        }
        if (blocks.any {
                val t = it.text.trim()
                val st = it.secondaryText.trim()
                (resolveHighConfidenceLayoutText(it, PROFILE_ACTION_LANDMARKS) ?: t) in PROFILE_ACTION_LANDMARKS ||
                    (hasValidHighConfidence(it.secondaryConfidence) && st in PROFILE_ACTION_LANDMARKS)
            }
        ) {
            return MeMenuSkipDecision(MeMenuRegionRecheckState.SKIPPED_PROFILE_CONTEXT)
        }
        if (blocks.any { it.text.trim() in NON_CHAT_PAGE_MARKERS }) {
            return MeMenuSkipDecision(
                MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT,
                MeNonMeContextSource.PRIMARY_NON_ME_MARKER,
            )
        }
        if (blocks.any { hasValidHighConfidence(it.secondaryConfidence) && it.secondaryText.trim() in NON_CHAT_PAGE_MARKERS }) {
            return MeMenuSkipDecision(
                MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT,
                MeNonMeContextSource.SECONDARY_NON_ME_MARKER,
            )
        }
        val rightSelfBlocks = blocks.filter { b ->
            b.boundsNorm.size == 4 &&
                b.boundsNorm[1] in 240..855 &&
                (b.boundsNorm[2] - b.boundsNorm[0]) >= 50 &&
                b.text.trim() !in ME_TAB_LANDMARKS &&
                classifySide(b.boundsNorm) == ChatBubbleSide.RIGHT_SELF
        }
        if (rightSelfBlocks.isNotEmpty()) {
            if (!hasHighConfMeTabLandmarks(blocks)) {
                return MeMenuSkipDecision(
                    MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT,
                    MeNonMeContextSource.LANDMARKS_INSUFFICIENT,
                )
            }
            if (rightSelfBlocks.any { it.hasBubbleContainerProof }) {
                return MeMenuSkipDecision(
                    MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT,
                    MeNonMeContextSource.REAL_BUBBLE,
                )
            }
            if (pixelReader == null || widthPx < 64 || heightPx < 64) {
                return MeMenuSkipDecision(
                    MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT,
                    MeNonMeContextSource.NO_PIXELS,
                )
            }
            var sawSamplingInsufficient = false
            for (b in rightSelfBlocks) {
                when (inspectRightSideMeCardOnPixels(b.boundsNorm, widthPx, heightPx, pixelReader)) {
                    RightSideMeCardPixelCheck.SUSPECTED_BUBBLE -> {
                        return MeMenuSkipDecision(
                            MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT,
                            MeNonMeContextSource.RIGHT_SUSPECTED_BUBBLE,
                        )
                    }
                    RightSideMeCardPixelCheck.SAMPLING_INSUFFICIENT -> sawSamplingInsufficient = true
                    RightSideMeCardPixelCheck.UNIFORM_CARD -> Unit
                }
            }
            if (sawSamplingInsufficient) {
                return MeMenuSkipDecision(
                    MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT,
                    MeNonMeContextSource.RIGHT_CARD_SAMPLING_INSUFFICIENT,
                )
            }
        }
        return null
    }

    private fun classifyMeNonCandidateContextSkipReason(
        blocks: List<OcrLineBlock>,
        widthPx: Int = 0,
        heightPx: Int = 0,
        pixelReader: ((px: Int, py: Int) -> Int)? = null,
    ): MeMenuRegionRecheckState? = classifyMeNonCandidateContextSkipDecision(blocks, widthPx, heightPx, pixelReader)?.state

    private fun isMeNonCandidateContextForMenuRecheck(
        blocks: List<OcrLineBlock>,
        widthPx: Int = 0,
        heightPx: Int = 0,
        pixelReader: ((px: Int, py: Int) -> Int)? = null,
    ): Boolean = classifyMeNonCandidateContextSkipReason(blocks, widthPx, heightPx, pixelReader) != null

    private fun classifyMeWechatIdLabelSkipReason(blocks: List<OcrLineBlock>): MeMenuRegionRecheckState? {
        val observed = collectObservedMeWechatIds(blocks)
        if (observed.hasConflict) return MeMenuRegionRecheckState.SKIPPED_ID_CONFLICT

        val upper = blocks.filter { it.boundsNorm.size == 4 && !it.hasBubbleContainerProof && it.boundsNorm[1] in 0 until 300 }
        if (upper.isEmpty()) return MeMenuRegionRecheckState.SKIPPED_ID_LABEL_MISSING

        val allSeenIds = observed.allLabeledFullIds

        val hasHighLandmarks = hasHighConfMeTabLandmarks(blocks)
        var hasCredibleInlineLabel = false
        var sawLowConfIdCandidate = false
        val splitLabels = ArrayList<OcrLineBlock>()
        for (b in upper) {
            val txt = b.text.trim()
            val cleanPrefixTxt = txt.removePrefix("|")
            val inlineId = meAccount(cleanPrefixTxt)
            if (inlineId != null && WECHAT_ID_LABEL_PREFIX_REGEX.matches(cleanPrefixTxt)) {
                val confOk = hasCorroboratedTextConfidence(b, allowWechatIdLabelColonFold = true) ||
                    (hasValidHighConfidence(b.secondaryConfidence) && meAccount(b.secondaryText) == inlineId) ||
                    (b.recheckedMeId.isNotEmpty() && b.recheckedMeId == inlineId) ||
                    (hasSpuriousIdStroke(b) && hasValidHighConfidence(b.confidence)) ||
                    (b.confidence.isFinite() && (b.confidence >= 0.40f || (hasHighLandmarks && isEligibleForSecondPass(b.confidence))))
                if (confOk) {
                    hasCredibleInlineLabel = true
                } else {
                    sawLowConfIdCandidate = true
                }
            } else if (WECHAT_ID_LABEL_ONLY_REGEX.matches(txt)) {
                splitLabels.add(b)
            }
        }
        if (hasCredibleInlineLabel) return null

        for (labelBlock in splitLabels) {
            val labelConfOk = hasCorroboratedTextConfidence(labelBlock, allowWechatIdLabelColonFold = true) ||
                (labelBlock.confidence.isFinite() && (labelBlock.confidence >= 0.50f || (hasHighLandmarks && isEligibleForSecondPass(labelBlock.confidence))))
            if (!labelConfOk) {
                sawLowConfIdCandidate = true
                continue
            }
            val labelRowY = (labelBlock.boundsNorm[1] + labelBlock.boundsNorm[3]) / 2
            val adjMatches = upper.filter { b ->
                if (b === labelBlock) return@filter false
                val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                val t = b.text.trim()
                abs(cy - labelRowY) <= 16 &&
                    (b.boundsNorm[0] - labelBlock.boundsNorm[2]) in -8..85 &&
                    !WECHAT_ID_LABEL_ONLY_REGEX.matches(t) &&
                    WeChatInAppAccountDetector.isValidFullWechatId(t)
            }
            if (adjMatches.size == 1) {
                val adj = adjMatches[0]
                val adjId = adj.text.trim()
                if (allSeenIds.isEmpty() || allSeenIds == setOf(adjId)) {
                    val adjConfOk = hasCorroboratedTextConfidence(adj, allowWechatIdLabelColonFold = false) ||
                        (hasValidHighConfidence(adj.secondaryConfidence) && adj.secondaryText.trim() == adjId) ||
                        (adj.confidence.isFinite() && (adj.confidence >= 0.40f || (hasHighLandmarks && isEligibleForSecondPass(adj.confidence))))
                    if (adjConfOk) return null
                    sawLowConfIdCandidate = true
                }
            }
        }
        return if (sawLowConfIdCandidate) {
            MeMenuRegionRecheckState.SKIPPED_ID_LOW_CONF
        } else {
            MeMenuRegionRecheckState.SKIPPED_ID_LABEL_MISSING
        }
    }

    internal fun hasSufficientMeWechatIdLabelForMenuRecheck(
        blocks: List<OcrLineBlock>,
        widthPx: Int = 0,
        heightPx: Int = 0,
        pixelReader: ((px: Int, py: Int) -> Int)? = null,
    ): Boolean {
        if (isMeNonCandidateContextForMenuRecheck(blocks, widthPx, heightPx, pixelReader)) return false
        return classifyMeWechatIdLabelSkipReason(blocks) == null
    }

    internal fun classifyMeMenuRecheckSkipDecision(
        blocks: List<OcrLineBlock>,
        widthPx: Int = 0,
        heightPx: Int = 0,
        pixelReader: ((px: Int, py: Int) -> Int)? = null,
    ): MeMenuSkipDecision? {
        classifyMeNonCandidateContextSkipDecision(blocks, widthPx, heightPx, pixelReader)?.let { return it }
        val detail = analyzeMeMenuRows(blocks).detail
        if (detail == MeTabLayoutFailureDetail.OK) {
            return MeMenuSkipDecision(MeMenuRegionRecheckState.ALREADY_COMPLETE)
        }
        classifyMeWechatIdLabelSkipReason(blocks)?.let { return MeMenuSkipDecision(it) }
        return if (detail == MeTabLayoutFailureDetail.MENU_ROWS_INSUFFICIENT ||
            detail == MeTabLayoutFailureDetail.BOTTOM_TABS_MISSING ||
            detail == MeTabLayoutFailureDetail.MENU_ALIGNMENT_INVALID
        ) {
            null
        } else {
            MeMenuSkipDecision(MeMenuRegionRecheckState.SKIPPED_ID_LABEL_MISSING)
        }
    }

    internal fun classifyMeMenuRecheckSkipReason(
        blocks: List<OcrLineBlock>,
        widthPx: Int = 0,
        heightPx: Int = 0,
        pixelReader: ((px: Int, py: Int) -> Int)? = null,
    ): MeMenuRegionRecheckState? = classifyMeMenuRecheckSkipDecision(blocks, widthPx, heightPx, pixelReader)?.state

    internal fun shouldConsiderMeMenuRegionRecheck(
        blocks: List<OcrLineBlock>,
        widthPx: Int = 0,
        heightPx: Int = 0,
        pixelReader: ((px: Int, py: Int) -> Int)? = null,
    ): Boolean = classifyMeMenuRecheckSkipReason(blocks, widthPx, heightPx, pixelReader) == null

    private data class MeMenuCandidateStrip(
        val tightNorm: IntArray,
        val variants: List<IntArray>,
        val positionValid: Boolean,
    )

    private fun rgbDistance(c1: Int, c2: Int): Int =
        abs(((c1 ushr 16) and 0xFF) - ((c2 ushr 16) and 0xFF)) +
            abs(((c1 ushr 8) and 0xFF) - ((c2 ushr 8) and 0xFF)) +
            abs((c1 and 0xFF) - (c2 and 0xFF))

    private fun detectUniformCardBgAtRow(
        py: Int,
        widthPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        sampleNormXs: IntArray = intArrayOf(16, 32, 48, 250, 310, 976, 988),
    ): Pair<Int, Int>? {
        val sampleXs = IntArray(sampleNormXs.size) { idx ->
            ((widthPx * sampleNormXs[idx]) / 1000).coerceIn(0, widthPx - 1)
        }
        val samples = IntArray(sampleXs.size) { pixelReader(sampleXs[it], py) }
        val minAgree = maxOf(4, (samples.size * 2) / 3)
        for (candidate in samples) {
            if (samples.count { rgbDistance(it, candidate) <= 18 } >= minAgree) {
                return candidate to pixelLuma(candidate)
            }
        }
        return null
    }

    private fun hasUniformFullWidthCardRow(
        minX: Int,
        maxX: Int,
        minY: Int,
        maxY: Int,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        rowBgRgb: Int,
        blocks: List<OcrLineBlock> = emptyList(),
    ): Boolean {
        val midY = ((minY + maxY) / 2).coerceIn(0, heightPx - 1)
        val midX = ((minX + maxX) / 2).coerceIn(0, widthPx - 1)
        val leftSamples = listOf(16, 32, 48).count { nx ->
            val px = ((nx * widthPx) / 1000).coerceIn(0, widthPx - 1)
            rgbDistance(pixelReader(px, midY), rowBgRgb) <= 20
        }
        if (leftSamples < 2) return false
        val rightSamples = listOf(960, 976, 988).count { nx ->
            val px = ((nx * widthPx) / 1000).coerceIn(0, widthPx - 1)
            rgbDistance(pixelReader(px, midY), rowBgRgb) <= 20
        }
        if (rightSamples < 2) {
            val maxXNorm = pxToNormCeil(maxX + 1, widthPx)
            if (maxXNorm >= 940) return false
            val y1Norm = pxToNormFloor(minY, heightPx)
            val y2Norm = pxToNormCeil(maxY + 1, heightPx)
            val midNormY = ((y1Norm + y2Norm) / 2).coerceIn(0, 999)
            val overlappingSpans = blocks.mapNotNull { blk ->
                val ob = blk.boundsNorm
                if (ob.size == 4 && midNormY in (ob[1] - 2)..(ob[3] + 2)) {
                    (ob[0] - 8)..(ob[2] + 8)
                } else {
                    null
                }
            }
            val corrPool = ((maxXNorm + 12).coerceAtMost(935)..935 step 15).filter { nx ->
                overlappingSpans.none { nx in it }
            }
            val corrXs = if (corrPool.size >= 5) {
                (0 until 5).map { i -> corrPool[(i * (corrPool.size - 1)) / 4] }
            } else {
                corrPool
            }
            val corrMatches = corrXs.count { nx ->
                val px = ((nx * widthPx) / 1000).coerceIn(0, widthPx - 1)
                rgbDistance(pixelReader(px, midY), rowBgRgb) <= 20
            }
            val edgeMatches = listOf(990, 995).any { nx ->
                val px = ((nx * widthPx) / 1000).coerceIn(0, widthPx - 1)
                rgbDistance(pixelReader(px, midY), rowBgRgb) <= 20
            }
            val iconVerticalMatches = run {
                val px = ((965 * widthPx) / 1000).coerceIn(0, widthPx - 1)
                val pyTop = (((y1Norm - 10).coerceAtLeast(0) * heightPx) / 1000).coerceIn(0, heightPx - 1)
                val pyBot = (((y2Norm + 10).coerceAtMost(999) * heightPx) / 1000).coerceIn(0, heightPx - 1)
                rgbDistance(pixelReader(px, pyTop), rowBgRgb) <= 20 &&
                    rgbDistance(pixelReader(px, pyBot), rowBgRgb) <= 20
            }
            if (corrXs.size < 3 || corrMatches < minOf(3, corrXs.size) || (!edgeMatches && !iconVerticalMatches)) {
                return false
            }
        }
        val rowH = maxY - minY + 1
        val aboveY = (minY - maxOf(2, rowH / 5)).coerceIn(0, heightPx - 1)
        val belowY = (maxY + maxOf(2, rowH / 5)).coerceIn(0, heightPx - 1)
        val rightPadX = (maxX + maxOf(4, rowH / 3)).coerceIn(0, widthPx - 1)
        if (rgbDistance(pixelReader(rightPadX, midY), rowBgRgb) > 20) {
            return false
        }
        fun isHorizontalDividerRow(y: Int, outsideY: Int): Boolean {
            val cMid = pixelReader(midX, y)
            if (rgbDistance(cMid, rowBgRgb) <= 20) return true
            if (rgbDistance(pixelReader(midX, outsideY), rowBgRgb) > 20) return false
            val spanXs = intArrayOf(
                ((250 * widthPx) / 1000).coerceIn(0, widthPx - 1),
                ((500 * widthPx) / 1000).coerceIn(0, widthPx - 1),
                ((750 * widthPx) / 1000).coerceIn(0, widthPx - 1),
            )
            return spanXs.all { sx ->
                rgbDistance(pixelReader(sx, y), cMid) <= 28 &&
                    rgbDistance(pixelReader(sx, outsideY), rowBgRgb) <= 20
            }
        }
        val farStep = maxOf(4, rowH / 4)
        if (!isHorizontalDividerRow(aboveY, (aboveY - farStep).coerceAtLeast(0)) ||
            !isHorizontalDividerRow(belowY, (belowY + farStep).coerceAtMost(heightPx - 1))
        ) {
            return false
        }
        // Reject tinted chat bubble containers whose padded border pixels were absorbed into the ink box.
        val borderPts = listOf(
            pixelReader(midX, minY),
            pixelReader(midX, maxY),
            pixelReader(minX, midY),
            pixelReader(maxX, midY),
        )
        if (borderPts.all { rgbDistance(it, rowBgRgb) > 20 }) {
            val rowBgLuma = pixelLuma(rowBgRgb)
            var maxDeltaFromBg = 0
            for (px in minX..maxX step maxOf(1, (maxX - minX) / 24)) {
                val d = abs(pixelLuma(pixelReader(px, midY)) - rowBgLuma)
                if (d > maxDeltaFromBg) maxDeltaFromBg = d
            }
            val allBordersMidContrast = borderPts.all { bp ->
                val bDelta = abs(pixelLuma(bp) - rowBgLuma)
                maxDeltaFromBg >= bDelta + 45 || borderPts.all { rgbDistance(it, bp) <= 24 } && maxDeltaFromBg >= 60 && bDelta in 12..120
            }
            if (allBordersMidContrast && borderPts.any { abs(pixelLuma(it) - rowBgLuma) + 45 <= maxDeltaFromBg }) {
                return false
            }
        }
        return true
    }

    private fun pxToNormFloor(p: Int, total: Int): Int =
        if (total <= 0) 0 else ((p * 1000) / total).coerceIn(0, 1000)

    private fun pxToNormCeil(p: Int, total: Int): Int =
        if (total <= 0) 0 else ((p * 1000 + total - 1) / total).coerceIn(0, 1000)

    private fun scanMeMenuCandidatesFromPixels(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        searchTopNorm: Int,
        searchBotNorm: Int,
        anchorLeftNorm: Int?,
    ): Pair<List<MeMenuCandidateStrip>, Boolean> {
        val searchTopPx = ((searchTopNorm * heightPx) / 1000).coerceIn(0, heightPx - 1)
        val searchBotPx = (((searchBotNorm * heightPx) / 1000) - 1).coerceIn(searchTopPx, heightPx - 1)
        val scanLeftPx = ((25 * widthPx) / 1000).coerceIn(0, widthPx - 1)
        val scanRightPx = ((700 * widthPx) / 1000).coerceIn(scanLeftPx, widthPx - 1)
        val zoneH = searchBotPx - searchTopPx + 1
        if (zoneH < 16 || scanRightPx - scanLeftPx < 24) return emptyList<MeMenuCandidateStrip>() to false

        val lineHeightsPx = blocks.mapNotNull { b ->
            if (b.boundsNorm.size != 4) return@mapNotNull null
            val hn = b.boundsNorm[3] - b.boundsNorm[1]
            if (hn in 12..46) ((hn * heightPx) / 1000) else null
        }.sorted()
        val estLineHPx = if (lineHeightsPx.isNotEmpty()) {
            lineHeightsPx[lineHeightsPx.size / 2].coerceIn(14, maxOf(20, heightPx / 20))
        } else {
            ((20 * heightPx) / 1000).coerceIn(14, maxOf(20, heightPx / 20))
        }
        val minBandH = maxOf(6, (estLineHPx * 0.45f).toInt())
        val maxSingleBandH = maxOf(minBandH + 6, (estLineHPx * 1.95f).toInt())
        val minRowHits = maxOf(3, estLineHPx / 4)

        val rowCounts = IntArray(zoneH)
        val rowBgs = arrayOfNulls<Pair<Int, Int>>(zoneH)
        val dividerInkLimit = ((scanRightPx - scanLeftPx + 1) * 75) / 100
        val leftCheckPx = ((32 * widthPx) / 1000).coerceIn(0, widthPx - 1)
        for (ry in 0 until zoneH) {
            val py = searchTopPx + ry
            val bgPair = detectUniformCardBgAtRow(py, widthPx, pixelReader) ?: continue
            val (bgRgb, bgLuma) = bgPair
            // An inset horizontal divider spans the middle sample probes while the outer left margin stays at card bg.
            if (rgbDistance(pixelReader(leftCheckPx, py), bgRgb) > 20) continue
            rowBgs[ry] = bgPair
            var hits = 0
            for (px in scanLeftPx..scanRightPx) {
                if (isInkPixel(pixelReader(px, py), bgRgb, bgLuma)) {
                    hits++
                }
            }
            if (hits <= dividerInkLimit) {
                rowCounts[ry] = hits
            }
        }

        val rawBands = ArrayList<IntRange>()
        var bandStart = -1
        var gapRows = 0
        for (ry in 0 until zoneH) {
            if (rowCounts[ry] >= minRowHits) {
                if (bandStart < 0) bandStart = ry
                gapRows = 0
            } else if (bandStart >= 0) {
                gapRows++
                if (gapRows > 1) {
                    val bandEnd = (ry - gapRows).coerceAtLeast(bandStart)
                    rawBands.add(bandStart..bandEnd)
                    bandStart = -1
                    gapRows = 0
                }
            }
        }
        if (bandStart >= 0) {
            var end = zoneH - 1
            while (end > bandStart && rowCounts[end] < minRowHits) end--
            rawBands.add(bandStart..end)
        }

        val singleLineBands = ArrayList<IntRange>()
        var sawOversizeMultiLineBlob = false
        for (band in rawBands) {
            val h = band.last - band.first + 1
            if (h < minBandH) continue
            if (h <= maxSingleBandH) {
                singleLineBands.add(band)
            } else {
                val subThreshold = maxOf(minRowHits, (band.maxOf { rowCounts[it] } * 15) / 100)
                var sStart = -1
                var splitFound = false
                for (ry in band) {
                    if (rowCounts[ry] > subThreshold) {
                        if (sStart < 0) sStart = ry
                    } else if (sStart >= 0) {
                        val sh = (ry - 1) - sStart + 1
                        if (sh in minBandH..maxSingleBandH) {
                            singleLineBands.add(sStart until ry)
                            splitFound = true
                        }
                        sStart = -1
                    }
                }
                if (sStart >= 0) {
                    val sh = band.last - sStart + 1
                    if (sh in minBandH..maxSingleBandH) {
                        singleLineBands.add(sStart..band.last)
                        splitFound = true
                    }
                }
                if (!splitFound) sawOversizeMultiLineBlob = true
            }
        }

        val out = ArrayList<MeMenuCandidateStrip>()
        var sawInvalidPos = sawOversizeMultiLineBlob
        for ((bandIdx, band) in singleLineBands.withIndex()) {
            val bTopPx = searchTopPx + band.first
            val bBotPx = searchTopPx + band.last
            val bH = bBotPx - bTopPx + 1
            val midRy = (band.first + band.last) / 2
            val bgPair = rowBgs[midRy]
                ?: (band.first..band.last).firstNotNullOfOrNull { rowBgs[it] }
                ?: continue
            val (bgRgb, bgLuma) = bgPair
            val (_, bgChroma) = pixelChromaAndSat255(bgRgb)

            val scanW = scanRightPx - scanLeftPx + 1
            val colHits = IntArray(scanW)
            for (i in 0 until scanW) {
                val px = scanLeftPx + i
                var hits = 0
                for (py in bTopPx..bBotPx) {
                    if (isInkPixel(pixelReader(px, py), bgRgb, bgLuma)) hits++
                }
                colHits[i] = hits
            }

            data class HorizChunk(val startPx: Int, val endPx: Int)
            val splitGapPx = maxOf(3, (bH * 0.22f).toInt())
            val chunks = ArrayList<HorizChunk>()
            var cStart = -1
            var lastActive = -1
            for (i in 0 until scanW) {
                if (colHits[i] > 0) {
                    if (cStart < 0) cStart = i
                    lastActive = i
                } else if (cStart >= 0 && (i - lastActive) > splitGapPx) {
                    chunks.add(HorizChunk(scanLeftPx + cStart, scanLeftPx + lastActive))
                    cStart = -1
                    lastActive = -1
                }
            }
            if (cStart >= 0 && lastActive >= cStart) {
                chunks.add(HorizChunk(scanLeftPx + cStart, scanLeftPx + lastActive))
            }
            if (chunks.isEmpty()) continue

            fun chunkExtendsVerticallyOrHighChroma(chunk: HorizChunk): Boolean {
                val topCheckY = (bTopPx - maxOf(2, bH / 6)).coerceAtLeast(0)
                val botCheckY = (bBotPx + maxOf(2, bH / 6)).coerceAtMost(heightPx - 1)
                var hasAccent = false
                for (px in chunk.startPx..chunk.endPx) {
                    if (topCheckY < bTopPx && isInkPixel(pixelReader(px, topCheckY), bgRgb, bgLuma)) return true
                    if (botCheckY > bBotPx && isInkPixel(pixelReader(px, botCheckY), bgRgb, bgLuma)) return true
                    for (py in bTopPx..bBotPx step maxOf(1, bH / 4)) {
                        if (isHighChromaAccentPixel(pixelReader(px, py), bgChroma)) {
                            hasAccent = true
                        }
                    }
                }
                return hasAccent
            }

            var firstTextIdx = 0
            var leftGutterBoundaryPx = scanLeftPx
            if (chunks.size >= 2) {
                val c0 = chunks[0]
                val c1 = chunks[1]
                val c0X1Norm = pxToNormFloor(c0.startPx, widthPx)
                val c1X1Norm = pxToNormFloor(c1.startPx, widthPx)
                val gapToC1 = c1.startPx - c0.endPx - 1
                val c0W = c0.endPx - c0.startPx + 1
                val isIconLeading = c0X1Norm < 125 &&
                    c0W <= (bH * 1.65f).toInt() &&
                    c1X1Norm in 80..255 &&
                    (
                        gapToC1 >= maxOf(4, (bH * 0.40f).toInt()) ||
                            (anchorLeftNorm != null && abs(c1X1Norm - anchorLeftNorm) + 12 < abs(c0X1Norm - anchorLeftNorm)) ||
                            chunkExtendsVerticallyOrHighChroma(c0)
                        )
                if (isIconLeading) {
                    firstTextIdx = 1
                    leftGutterBoundaryPx = c0.endPx + maxOf(2, gapToC1 / 3)
                }
            }

            val mergeGapPx = maxOf(8, (bH * 0.75f).toInt())
            val maxTextRightPx = (520 * widthPx) / 1000
            val runStartPx = chunks[firstTextIdx].startPx
            var runEndPx = chunks[firstTextIdx].endPx
            for (ci in (firstTextIdx + 1) until chunks.size) {
                val nextChunk = chunks[ci]
                if (nextChunk.startPx - runEndPx - 1 > mergeGapPx) break
                if (nextChunk.endPx > maxTextRightPx && pxToNormCeil(nextChunk.endPx + 1, widthPx) > 550) break
                runEndPx = nextChunk.endPx
            }

            var minX = Int.MAX_VALUE
            var minY = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var maxY = Int.MIN_VALUE
            for (py in bTopPx..bBotPx) {
                for (px in runStartPx..runEndPx) {
                    if (isInkPixel(pixelReader(px, py), bgRgb, bgLuma)) {
                        if (px < minX) minX = px
                        if (px > maxX) maxX = px
                        if (py < minY) minY = py
                        if (py > maxY) maxY = py
                    }
                }
            }
            if (maxX <= minX || maxY <= minY) continue
            val tightH = maxY - minY + 1
            val tightW = maxX - minX + 1
            if (tightH < minBandH || tightH > maxSingleBandH || tightW < maxOf(tightH, estLineHPx)) {
                sawInvalidPos = true
                continue
            }

            if (!hasUniformFullWidthCardRow(minX, maxX, minY, maxY, widthPx, heightPx, pixelReader, bgRgb, blocks)) {
                sawInvalidPos = true
                continue
            }

            val tightNorm = clampNormalizedRect(
                pxToNormFloor(minX, widthPx),
                pxToNormFloor(minY, heightPx),
                pxToNormCeil(maxX + 1, widthPx),
                pxToNormCeil(maxY + 1, heightPx),
            ) ?: continue

            val posValid = tightNorm[0] in 80..235 &&
                tightNorm[2] <= 510 &&
                tightNorm[1] in searchTopNorm..searchBotNorm &&
                (anchorLeftNorm == null || abs(tightNorm[0] - anchorLeftNorm) <= 45)
            if (!posValid) {
                sawInvalidPos = true
                out.add(MeMenuCandidateStrip(tightNorm, emptyList(), positionValid = false))
                continue
            }

            val prevBot = if (bandIdx > 0) searchTopPx + singleLineBands[bandIdx - 1].last else (searchTopPx - 1)
            val nextTop = if (bandIdx + 1 < singleLineBands.size) searchTopPx + singleLineBands[bandIdx + 1].first else (searchBotPx + 1)
            val padX = maxOf(2, tightH / 6)
            val padY = maxOf(1, tightH / 8)
            val safeL = (minX - padX).coerceAtLeast(leftGutterBoundaryPx).coerceIn(0, widthPx - 1)
            val safeT = (minY - padY).coerceAtLeast(prevBot + 2).coerceIn(0, heightPx - 1)
            val safeR = (maxX + 1 + padX).coerceAtMost(maxTextRightPx).coerceIn(safeL + 1, widthPx)
            val safeB = (maxY + 1 + padY).coerceAtMost(nextTop - 1).coerceIn(safeT + 1, heightPx)
            val paddedNorm = clampNormalizedRect(
                pxToNormFloor(safeL, widthPx),
                pxToNormFloor(safeT, heightPx),
                pxToNormCeil(safeR, widthPx),
                pxToNormCeil(safeB, heightPx),
            )
            val variants = if (paddedNorm != null && !paddedNorm.contentEquals(tightNorm)) {
                listOf(tightNorm, paddedNorm)
            } else {
                listOf(tightNorm)
            }
            out.add(MeMenuCandidateStrip(tightNorm, variants, positionValid = true))
        }
        return out to sawInvalidPos
    }

    private data class ConfirmedMeMenuRowsExtraction(
        val rows: List<Pair<String, OcrLineBlock>> = emptyList(),
        val hasAlignmentOrOverlapConflict: Boolean = false,
        val hasDuplicateLandmark: Boolean = false,
    )

    // Extracts already reliably confirmed independent menu rows for anchor, alignment,
    // deduplication, overlap avoidance, and probe budgeting without changing fail-closed empty sets in meMenuRows().
    private fun collectIndependentConfirmedMeMenuRows(
        blocks: List<OcrLineBlock>,
        bottomTabMinTopNorm: Int,
    ): ConfirmedMeMenuRowsExtraction {
        val maxMenuTopNorm = minOf(850, bottomTabMinTopNorm - 10)
        val rawConfirmed = blocks.mapNotNull { line ->
            val b = line.boundsNorm
            if (b.size != 4 || line.hasBubbleContainerProof) return@mapNotNull null
            if (b[0] !in 80..235 || b[2] !in 175..510 || b[1] !in 205..maxMenuTopNorm || line.text.trim() !in ME_TAB_LANDMARKS || !hasValidHighConfidence(line.confidence)) return@mapNotNull null
            val label = resolveHighConfidenceLayoutText(line, ME_TAB_LANDMARKS) ?: return@mapNotNull null
            label to line
        }.sortedWith(compareBy<Pair<String, OcrLineBlock>> { it.second.boundsNorm[1] }.thenBy { it.second.boundsNorm[0] })

        if (rawConfirmed.isEmpty()) return ConfirmedMeMenuRowsExtraction()

        val seenLabels = HashSet<String>()
        var hasDuplicate = false
        for ((label, _) in rawConfirmed) {
            if (!seenLabels.add(label)) {
                hasDuplicate = true
            }
        }
        val minX1 = rawConfirmed.minOf { it.second.boundsNorm[0] }
        val maxX1 = rawConfirmed.maxOf { it.second.boundsNorm[0] }
        val hasMisalignment = rawConfirmed.size >= 2 && (maxX1 - minX1 > 45)
        val hasOverlapOrCrowded = rawConfirmed.zipWithNext().any { (a, b) ->
            val ab = a.second.boundsNorm
            val bb = b.second.boundsNorm
            bb[1] - ab[1] < 35 || bb[1] <= ab[3]
        }
        return ConfirmedMeMenuRowsExtraction(
            rows = rawConfirmed,
            hasAlignmentOrOverlapConflict = hasMisalignment || hasOverlapOrCrowded,
            hasDuplicateLandmark = hasDuplicate,
        )
    }

    internal fun recheckMeTabMenuRegion(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        readStrip: (IntArray) -> ProfileStripReadOutcome,
        debugBuild: Boolean = com.touchlink.android.BuildConfig.DEBUG,
    ): List<OcrLineBlock> {
        if (widthPx < 64 || heightPx < 64 || blocks.isEmpty()) {
            return attachMenuRegionRecheckState(blocks, MeMenuRegionRecheckState.NOT_RUN, debugBuild)
        }
        classifyMeMenuRecheckSkipDecision(blocks, widthPx, heightPx, pixelReader)?.let { skipDecision ->
            return attachMenuRegionRecheckState(
                blocks = blocks,
                state = skipDecision.state,
                debugBuild = debugBuild,
                nonMeContextSource = skipDecision.nonMeSource,
            )
        }

        val upperLabels = blocks.filter {
            it.boundsNorm.size == 4 &&
                !it.hasBubbleContainerProof &&
                it.boundsNorm[1] in 0 until 300 &&
                (WECHAT_ID_LABEL_PREFIX_REGEX.matches(it.text.trim()) || WECHAT_ID_LABEL_ONLY_REGEX.matches(it.text.trim()))
        }
        val labelMaxBot = upperLabels.maxOfOrNull { it.boundsNorm[3] } ?: 185
        val bottomTabMinTop = blocks.filter { b ->
            b.boundsNorm.size == 4 &&
                b.boundsNorm[1] >= 840 &&
                (b.text.trim() in HOME_TAB_SLOTS_SET || b.secondaryText.trim() in HOME_TAB_SLOTS_SET)
        }.minOfOrNull { it.boundsNorm[1] } ?: 860
        val searchTopNorm = maxOf(190, labelMaxBot + 10)
        val searchBotNorm = minOf(855, bottomTabMinTop - 10)
        if (searchBotNorm <= searchTopNorm + 20) {
            return attachMenuRegionRecheckState(blocks, MeMenuRegionRecheckState.INVALID_POSITION, debugBuild)
        }

        val confirmedExtraction = collectIndependentConfirmedMeMenuRows(
            blocks = blocks,
            bottomTabMinTopNorm = bottomTabMinTop,
        )
        if (confirmedExtraction.hasAlignmentOrOverlapConflict || confirmedExtraction.hasDuplicateLandmark) {
            return attachMenuRegionRecheckState(blocks, MeMenuRegionRecheckState.INVALID_POSITION, debugBuild)
        }
        val existingConfirmedPairs = confirmedExtraction.rows
        val existingConfirmedRows = existingConfirmedPairs.map { it.second }
        val anchorLeftNorm = existingConfirmedRows.minOfOrNull { it.boundsNorm[0] }
        val (candidates, sawScanInvalidPos) = scanMeMenuCandidatesFromPixels(
            blocks = blocks,
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = pixelReader,
            searchTopNorm = searchTopNorm,
            searchBotNorm = searchBotNorm,
            anchorLeftNorm = anchorLeftNorm,
        )

        val rawMenuLikeOutOfPos = blocks.any { b ->
            b.boundsNorm.size == 4 &&
                (b.boundsNorm[1] in 160..870) &&
                b.text.trim().any { c -> !c.isWhitespace() } &&
                (ME_TAB_LANDMARKS.any { lm -> b.text.trim() == lm || b.secondaryText.trim() == lm }) &&
                (b.boundsNorm[0] !in 80..235 || b.boundsNorm[2] > 510 || b.boundsNorm[1] !in searchTopNorm..searchBotNorm || b.hasBubbleContainerProof)
        }
        var invalidPositionSeen = sawScanInvalidPos || candidates.any { !it.positionValid } || rawMenuLikeOutOfPos

        val unconfirmedValidCandidates = ArrayList<MeMenuCandidateStrip>()
        for (cand in candidates) {
            if (!cand.positionValid || cand.variants.isEmpty()) continue
            val b = cand.tightNorm
            val matchesConfirmedRow = existingConfirmedRows.any { ex ->
                val eb = ex.boundsNorm
                !(eb[3] + 6 < b[1] || b[3] + 6 < eb[1]) &&
                    abs(b[1] - eb[1]) <= 15 &&
                    abs(b[3] - eb[3]) <= 15
            }
            if (matchesConfirmedRow) {
                continue
            }
            val overlapsOrCrowdedConfirmed = existingConfirmedRows.any { ex ->
                val eb = ex.boundsNorm
                !(eb[3] + 4 < b[1] || b[3] + 4 < eb[1]) || abs(b[1] - eb[1]) < 35
            }
            if (overlapsOrCrowdedConfirmed) {
                invalidPositionSeen = true
                continue
            }
            unconfirmedValidCandidates.add(cand)
        }

        if (unconfirmedValidCandidates.isEmpty()) {
            val failState = if (invalidPositionSeen) {
                MeMenuRegionRecheckState.INVALID_POSITION
            } else {
                MeMenuRegionRecheckState.MISSING_CANDIDATES
            }
            return attachMenuRegionRecheckState(blocks, failState, debugBuild)
        }

        val resolvedLandmarkNames = existingConfirmedPairs.map { it.first }.toMutableSet()
        val acceptedBlocks = ArrayList<OcrLineBlock>()
        var probedValidCount = 0
        var lowConfCount = 0
        var alignmentRejectedCount = 0
        var duplicateRejectedCount = 0
        var interruptedByTimeout = false
        var interruptedByBudget = false

        val maxCandidates = 6
        var candidateProcessed = 0
        for (cand in unconfirmedValidCandidates) {
            if (candidateProcessed >= maxCandidates) break
            val b = cand.tightNorm
            candidateProcessed++
            probedValidCount++

            var matchedLabel: String? = null
            var matchedConf = 0.0f
            var conflictHit = false
            val seenCandidateWords = LinkedHashSet<String>()

            for ((vIdx, variant) in cand.variants.withIndex()) {
                val outcome = readStrip(variant)
                if (outcome.interrupted) {
                    if (outcome.budgetExhausted) {
                        interruptedByBudget = true
                    } else {
                        interruptedByTimeout = true
                    }
                    break
                }
                val res = outcome.result ?: continue
                val txt = res.text.trim()
                if (txt.isEmpty()) continue
                if ('\n' in txt || '\r' in txt) {
                    conflictHit = true
                    break
                }
                if (txt in PROFILE_ACTION_LANDMARKS || txt in NON_CHAT_PAGE_MARKERS || txt in CHAT_INPUT_OCR_CHROME) {
                    return attachMenuRegionRecheckState(blocks, MeMenuRegionRecheckState.ABORTED_NON_ME_PROBE, debugBuild)
                }
                if (res.confidence.isFinite() && res.confidence > 0.0f) {
                    seenCandidateWords.add(txt)
                }
                if (hasValidHighConfidence(res.confidence) && txt in ME_TAB_LANDMARKS) {
                    if (matchedLabel == null) {
                        matchedLabel = txt
                        matchedConf = res.confidence
                    } else if (matchedLabel != txt) {
                        conflictHit = true
                        break
                    } else {
                        matchedConf = minOf(matchedConf, res.confidence)
                    }
                    // If tight exact read already returned clean high-confidence whitelist match, stop unless checking next only when tight missed.
                    if (vIdx == 0) break
                }
            }
            if (interruptedByTimeout || interruptedByBudget) break
            if (conflictHit || seenCandidateWords.count { it in ME_TAB_LANDMARKS } > 1) {
                lowConfCount++
                continue
            }
            val finalLabel = matchedLabel
            if (finalLabel == null || !hasValidHighConfidence(matchedConf)) {
                lowConfCount++
                continue
            }
            if (finalLabel in resolvedLandmarkNames) {
                duplicateRejectedCount++
                continue
            }
            val allCurrentRows = existingConfirmedRows + acceptedBlocks
            if (allCurrentRows.isNotEmpty()) {
                val minX1 = minOf(allCurrentRows.minOf { it.boundsNorm[0] }, b[0])
                val maxX1 = maxOf(allCurrentRows.maxOf { it.boundsNorm[0] }, b[0])
                val violatesSpacingOrOverlap = allCurrentRows.any { ex ->
                    val eb = ex.boundsNorm
                    abs(b[1] - eb[1]) < 35 || !(eb[3] < b[1] || b[3] < eb[1])
                }
                if (maxX1 - minX1 > 45 || violatesSpacingOrOverlap) {
                    alignmentRejectedCount++
                    continue
                }
            }
            resolvedLandmarkNames.add(finalLabel)
            acceptedBlocks.add(
                OcrLineBlock(
                    text = "",
                    boundsNorm = b,
                    confidence = 0.0f,
                    secondaryText = finalLabel,
                    secondaryConfidence = matchedConf,
                    recheckedMeMenuLandmark = finalLabel,
                ),
            )
        }

        if (interruptedByTimeout || interruptedByBudget || acceptedBlocks.isEmpty()) {
            val failState = when {
                interruptedByTimeout -> MeMenuRegionRecheckState.ABORTED_TIMEOUT
                interruptedByBudget -> MeMenuRegionRecheckState.SKIPPED_BUDGET
                duplicateRejectedCount > 0 || invalidPositionSeen || alignmentRejectedCount > 0 -> MeMenuRegionRecheckState.INVALID_POSITION
                lowConfCount > 0 -> MeMenuRegionRecheckState.LOW_CONFIDENCE
                probedValidCount == 0 -> MeMenuRegionRecheckState.MISSING_CANDIDATES
                else -> MeMenuRegionRecheckState.LOW_CONFIDENCE
            }
            return attachMenuRegionRecheckState(blocks, failState, debugBuild)
        }

        if (duplicateRejectedCount > 0 || alignmentRejectedCount > 0) {
            return attachMenuRegionRecheckState(blocks, MeMenuRegionRecheckState.INVALID_POSITION, debugBuild)
        }

        val merged = blocks + acceptedBlocks
        val postAnalysis = analyzeMeMenuRows(merged)
        if (postAnalysis.detail == MeTabLayoutFailureDetail.OK) {
            return attachMenuRegionRecheckState(merged, MeMenuRegionRecheckState.HIT, debugBuild)
        }
        val incompleteState = when {
            postAnalysis.detail == MeTabLayoutFailureDetail.MENU_ALIGNMENT_INVALID -> MeMenuRegionRecheckState.INVALID_POSITION
            duplicateRejectedCount > 0 || invalidPositionSeen || alignmentRejectedCount > 0 -> MeMenuRegionRecheckState.INVALID_POSITION
            lowConfCount > 0 -> MeMenuRegionRecheckState.LOW_CONFIDENCE
            else -> MeMenuRegionRecheckState.MISSING_CANDIDATES
        }
        return attachMenuRegionRecheckState(blocks, incompleteState, debugBuild)
    }

    internal fun shouldConsiderProfileIdRecheck(blocks: List<OcrLineBlock>): Boolean {
        if (!isProfileCandidateLayout(blocks)) return false
        val observed = collectObservedProfileLabeledIds(blocks)
        if (observed.hasConflict) return false
        return observed.corroboratedIds.isEmpty()
    }

    internal fun shouldRunProfileIdRecheckAfterSegmentation(blocks: List<OcrLineBlock>): Boolean {
        if (!shouldConsiderProfileIdRecheck(blocks)) return false
        return blocks.any { resolveHighConfidenceLayoutText(it, PROFILE_ACTION_LANDMARKS) != null }
    }

    private fun isProfileDisplayTitleCandidateLine(b: OcrLineBlock, allBlocks: List<OcrLineBlock> = listOf(b)): Boolean {
        if (b.boundsNorm.size != 4 || b.hasBubbleContainerProof) return false
        val t = b.text.trim()
        if (t.isEmpty() || t.length > 32) return false
        // WeChat contact profile nickname sits to the right of the avatar (x1 >= 140), in the top
        // identity band (below status bar y>=95, above region row y~190). This excludes the top-left
        // back chevron (x1~37, y1~68) and every lower profile field row (朋友资料 y~271, 电话 y~308).
        if (b.boundsNorm[0] !in 140..700 || b.boundsNorm[1] !in 95..205) return false
        if (isProfileNonIdText(t) || isOtherNonIdFieldLabel(t)) return false
        if (t in PROFILE_NON_TITLE_LABELS || t in PROFILE_SECTION_STOP_LANDMARKS) return false
        if (WECHAT_ID_LABEL_PREFIX_REGEX.matchEntire(t) != null || t.startsWith("WeChat", ignoreCase = true)) return false
        if (t.all { ch -> ch.isDigit() || ch == '-' || ch == '+' || ch == ' ' }) return false
        // Exclude values on the same horizontal row as non-ID field labels such as 地区 / 电话 / 来源.
        for (other in allBlocks) {
            if (other === b || other.boundsNorm.size != 4) continue
            if (!isOtherNonIdFieldLabel(other.text)) continue
            val top = maxOf(b.boundsNorm[1], other.boundsNorm[1])
            val bot = minOf(b.boundsNorm[3], other.boundsNorm[3])
            if (bot > top) return false
        }
        return true
    }

    private fun resolveProfileTitleTextFromBlock(b: OcrLineBlock): String {
        val primary = b.text.trim()
        val secondary = b.secondaryText.trim()
        if (b.profileTitleRecheckState == ProfileTitleRecheckState.CONFIRMED.name &&
            b.recheckedProfileTitle.trim().isNotEmpty()
        ) {
            return b.recheckedProfileTitle.trim()
        }
        // Secondary model with high confidence cleanly omits the trailing gender/decorative icon glyph
        // (e.g. primary "点点息" 0.62 vs secondary "点点" 1.00).
        if (secondary.isNotEmpty() && hasValidHighConfidence(b.secondaryConfidence) &&
            (b.confidence < MIN_OCR_CONFIDENCE || b.mlkitCropCorroborated)
        ) {
            return secondary
        }
        return primary
    }

    private fun extractUpperProfileTitleBlock(blocks: List<OcrLineBlock>): OcrLineBlock? =
        blocks
            .filter { isProfileDisplayTitleCandidateLine(it, blocks) }
            .minByOrNull { it.boundsNorm[1] }

    private fun pixelLuma(rgb: Int): Int {
        val r = (rgb ushr 16) and 0xFF
        val g = (rgb ushr 8) and 0xFF
        val b = rgb and 0xFF
        return (r * 77 + g * 150 + b * 29) ushr 8
    }

    private fun isInkPixel(rgb: Int, bgRgb: Int, bgLuma: Int): Boolean {
        val dLuma = abs(pixelLuma(rgb) - bgLuma)
        if (dLuma >= 28) return true
        val dr = abs(((rgb ushr 16) and 0xFF) - ((bgRgb ushr 16) and 0xFF))
        val dg = abs(((rgb ushr 8) and 0xFF) - ((bgRgb ushr 8) and 0xFF))
        val db = abs((rgb and 0xFF) - (bgRgb and 0xFF))
        return maxOf(dr, dg, db) >= 36
    }

    internal fun extractProfileIdInkCandidatesFromPixels(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
    ): List<ProfileInkStripCandidate> {
        if (widthPx < 64 || heightPx < 64) return emptyList()
        val primaryTitle = extractUpperProfileTitleBlock(blocks)
        val stopMinTop = ((primaryTitle?.boundsNorm?.get(3)?.plus(6)) ?: 160).coerceIn(120, 740)
        val stopTopNorm = blocks
            .filter { b ->
                b.boundsNorm.size == 4 &&
                    b.boundsNorm[1] >= stopMinTop &&
                    ((resolveHighConfidenceLayoutText(b, PROFILE_SECTION_STOP_LANDMARKS) ?: b.text.trim()) in PROFILE_SECTION_STOP_LANDMARKS)
            }
            .minOfOrNull { it.boundsNorm[1] }
            ?.coerceIn(stopMinTop.coerceAtLeast(160), 760)
            ?: 600

        val upperBlocks = blocks.filter { b ->
            b.boundsNorm.size == 4 && b.boundsNorm[1] in 40 until stopTopNorm
        }
        val titleHeightNorm = if (primaryTitle != null) {
            (primaryTitle.boundsNorm[3] - primaryTitle.boundsNorm[1]).coerceIn(10, 80)
        } else {
            val heights = upperBlocks.mapNotNull { b ->
                (b.boundsNorm[3] - b.boundsNorm[1]).takeIf { it in 10..80 }
            }.sorted()
            if (heights.isEmpty()) 22 else heights[heights.size / 2]
        }
        val estLineHNorm = ((titleHeightNorm * 0.80f).toInt()).coerceIn(10, 56)

        val anchorLeftNorm = primaryTitle?.boundsNorm?.get(0)?.coerceIn(60, 700)
            ?: upperBlocks.map { it.boundsNorm[0] }.filter { it >= 120 && it <= 700 }.minOrNull()
            ?: return emptyList()

        val searchTopNorm = if (primaryTitle != null) {
            (primaryTitle.boundsNorm[3] + 1).coerceIn(40, (stopTopNorm - 8).coerceAtLeast(41))
        } else {
            70.coerceIn(40, (stopTopNorm - 8).coerceAtLeast(41))
        }
        val searchBottomNorm = (stopTopNorm - 2).coerceIn((searchTopNorm + 8).coerceAtMost(999), 999)
        if (searchBottomNorm <= searchTopNorm + 4) return emptyList()

        fun normXToPx(nx: Int): Int = ((nx.coerceIn(0, 1000) * widthPx) / 1000).coerceIn(0, widthPx - 1)
        fun normYToPx(ny: Int): Int = ((ny.coerceIn(0, 1000) * heightPx) / 1000).coerceIn(0, heightPx - 1)
        fun pxToNormFloor(p: Int, total: Int): Int = ((p * 1000) / total).coerceIn(0, 1000)
        fun pxToNormCeil(p: Int, total: Int): Int = ((p * 1000 + total - 1) / total).coerceIn(0, 1000)

        val anchorLeftPx = normXToPx(anchorLeftNorm)
        val estLineHPx = maxOf(8, ((estLineHNorm * heightPx) / 1000).coerceIn(8, heightPx / 4))
        val leftSlackPx = maxOf(4, (estLineHPx * 0.45f).toInt())
        val probeLeftPx = (anchorLeftPx - leftSlackPx).coerceIn(0, (widthPx - 16).coerceAtLeast(0))
        val scanRightPx = maxOf(probeLeftPx + 15, normXToPx(960)).coerceAtMost(widthPx - 1)
        val searchTopPx = normYToPx(searchTopNorm)
        val searchBottomPx = normYToPx(searchBottomNorm).coerceIn(searchTopPx, heightPx - 1)
        val zoneH = searchBottomPx - searchTopPx + 1
        val zoneW = scanRightPx - probeLeftPx + 1
        if (zoneH < 8 || zoneW < 24) return emptyList()

        // Estimate dominant background color across a sparse grid in the profile header column (works on light & dark themes).
        val bgSamplesX = 16
        val bgSamplesY = 12
        val bucketCounts = IntArray(32)
        val bucketRgbSum = LongArray(32 * 3)
        for (sy in 0 until bgSamplesY) {
            val py = (searchTopPx + (sy * (zoneH - 1)) / maxOf(1, bgSamplesY - 1)).coerceIn(searchTopPx, searchBottomPx)
            for (sx in 0 until bgSamplesX) {
                val px = (probeLeftPx + (sx * (zoneW - 1)) / maxOf(1, bgSamplesX - 1)).coerceIn(probeLeftPx, scanRightPx)
                val c = pixelReader(px, py)
                val luma = pixelLuma(c)
                val bIdx = (luma ushr 3).coerceIn(0, 31)
                bucketCounts[bIdx]++
                bucketRgbSum[bIdx * 3] += ((c ushr 16) and 0xFF).toLong()
                bucketRgbSum[bIdx * 3 + 1] += ((c ushr 8) and 0xFF).toLong()
                bucketRgbSum[bIdx * 3 + 2] += (c and 0xFF).toLong()
            }
        }
        var bestBucket = 0
        for (i in 1 until 32) {
            if (bucketCounts[i] > bucketCounts[bestBucket]) bestBucket = i
        }
        val bgCnt = maxOf(1, bucketCounts[bestBucket])
        val bgR = (bucketRgbSum[bestBucket * 3] / bgCnt).toInt().coerceIn(0, 255)
        val bgG = (bucketRgbSum[bestBucket * 3 + 1] / bgCnt).toInt().coerceIn(0, 255)
        val bgB = (bucketRgbSum[bestBucket * 3 + 2] / bgCnt).toInt().coerceIn(0, 255)
        val bgRgb = (0xFF shl 24) or (bgR shl 16) or (bgG shl 8) or bgB
        val bgLuma = pixelLuma(bgRgb)

        // Vertical row projection at 1px vertical resolution to isolate every individual horizontal row cleanly.
        val stepX = maxOf(1, estLineHPx / 10).coerceAtMost(3)
        val rowCounts = IntArray(zoneH)
        for (ry in 0 until zoneH) {
            val py = searchTopPx + ry
            var cnt = 0
            var minInkX = -1
            var maxInkX = -1
            var px = probeLeftPx
            while (px <= scanRightPx) {
                if (isInkPixel(pixelReader(px, py), bgRgb, bgLuma)) {
                    cnt++
                    if (minInkX < 0) minInkX = px
                    maxInkX = px
                }
                px += stepX
            }
            // Suppress full-width solid horizontal divider lines.
            val totalColsSampled = (zoneW + stepX - 1) / stepX
            val isDividerHairline = minInkX >= 0 &&
                (maxInkX - minInkX) > (zoneW * 7) / 10 &&
                cnt > (totalColsSampled * 65) / 100
            rowCounts[ry] = if (isDividerHairline) 0 else cnt
        }

        // Group contiguous active rows into vertical line bands; tolerate 0..1px horizontal stroke break inside a glyph,
        // and split tall multi-line bands at internal horizontal projection valleys if present.
        val minRowHits = maxOf(1, (2 / stepX).coerceAtLeast(1))
        val rawBands = ArrayList<IntRange>()
        var bandStart = -1
        var gapRows = 0
        for (ry in 0 until zoneH) {
            if (rowCounts[ry] >= minRowHits) {
                if (bandStart < 0) bandStart = ry
                gapRows = 0
            } else if (bandStart >= 0) {
                gapRows++
                if (gapRows > 1) {
                    val bandEnd = (ry - gapRows).coerceAtLeast(bandStart)
                    rawBands.add(bandStart..bandEnd)
                    bandStart = -1
                    gapRows = 0
                }
            }
        }
        if (bandStart >= 0) {
            var end = zoneH - 1
            while (end > bandStart && rowCounts[end] < minRowHits) end--
            rawBands.add(bandStart..end)
        }

        val minBandH = maxOf(6, (estLineHPx * 0.35f).toInt())
        val maxSingleBandH = maxOf(minBandH + 4, (estLineHPx * 1.80f).toInt())
        val singleLineBands = ArrayList<IntRange>()
        for (band in rawBands) {
            val h = band.last - band.first + 1
            if (h < minBandH) continue
            if (h <= maxSingleBandH) {
                singleLineBands.add(band)
            } else {
                // Attempt to split at clear internal horizontal valleys; otherwise reject merged multi-line/block blobs.
                val subThreshold = maxOf(minRowHits, (band.maxOf { rowCounts[it] } * 15) / 100)
                var sStart = -1
                for (ry in band) {
                    if (rowCounts[ry] > subThreshold) {
                        if (sStart < 0) sStart = ry
                    } else if (sStart >= 0) {
                        val sh = (ry - 1) - sStart + 1
                        if (sh in minBandH..maxSingleBandH) {
                            singleLineBands.add(sStart until ry)
                        }
                        sStart = -1
                    }
                }
                if (sStart >= 0) {
                    val sh = band.last - sStart + 1
                    if (sh in minBandH..maxSingleBandH) {
                        singleLineBands.add(sStart..band.last)
                    }
                }
            }
        }
        if (singleLineBands.isEmpty()) return emptyList()

        // For each single-line band, measure exact 1px column ink projection from anchorLeft, excluding left avatar & far icons.
        val maxIntraGapPx = maxOf(8, (estLineHPx * 1.50f).toInt())
        val minTextWidthPx = maxOf(minBandH * 3, estLineHPx * 3)
        val avatarProbeSlackPx = maxOf(4, (estLineHPx * 0.65f).toInt())
        val colScanLeftPx = (anchorLeftPx - avatarProbeSlackPx).coerceIn(0, (widthPx - 16).coerceAtLeast(0))

        data class ExtractedBand(
            val topPx: Int,
            val bottomPxExcl: Int,
            val tightNorm: IntArray,
            val prevBandBottomPx: Int,
            val nextBandTopPx: Int,
            val hasAvatarLeftBarrierPx: Int,
        )

        val extractedBands = ArrayList<ExtractedBand>()
        for ((bandIdx, band) in singleLineBands.withIndex()) {
            val bTopPx = searchTopPx + band.first
            val bBottomPx = searchTopPx + band.last
            val bH = bBottomPx - bTopPx + 1
            val scanW = scanRightPx - colScanLeftPx + 1
            if (scanW <= 0) continue

            // Also check vertical continuation outside this row to detect any tall avatar image touching left edge.
            val colHits = IntArray(scanW)
            for (i in 0 until scanW) {
                val px = colScanLeftPx + i
                var hits = 0
                for (py in bTopPx..bBottomPx) {
                    if (isInkPixel(pixelReader(px, py), bgRgb, bgLuma)) hits++
                }
                if (hits > 0 && px < anchorLeftPx) {
                    val topEdge = (bTopPx - 1).coerceAtLeast(0)
                    val topOuter = (bTopPx - maxOf(3, bH / 4)).coerceAtLeast(0)
                    val botEdge = (bBottomPx + 1).coerceAtMost(heightPx - 1)
                    val botOuter = (bBottomPx + maxOf(3, bH / 4)).coerceAtMost(heightPx - 1)
                    val bridgesTop = topOuter < topEdge &&
                        isInkPixel(pixelReader(px, topEdge), bgRgb, bgLuma) &&
                        isInkPixel(pixelReader(px, topOuter), bgRgb, bgLuma)
                    val bridgesBot = botOuter > botEdge &&
                        isInkPixel(pixelReader(px, botEdge), bgRgb, bgLuma) &&
                        isInkPixel(pixelReader(px, botOuter), bgRgb, bgLuma)
                    if (bridgesTop || bridgesBot) {
                        colHits[i] = -1
                        continue
                    }
                }
                colHits[i] = hits
            }

            // Find horizontal contiguous runs separated by gaps > maxIntraGapPx (and broken by avatar barriers colHits == -1).
            data class HorizRun(val startPx: Int, val endPx: Int)
            val runs = ArrayList<HorizRun>()
            var rStart = -1
            var lastActive = -1
            for (i in 0 until scanW) {
                if (colHits[i] < 0) {
                    if (rStart >= 0 && lastActive >= rStart) {
                        runs.add(HorizRun(colScanLeftPx + rStart, colScanLeftPx + lastActive))
                    }
                    rStart = -1
                    lastActive = -1
                    continue
                }
                if (colHits[i] > 0) {
                    if (rStart < 0) rStart = i
                    lastActive = i
                } else if (rStart >= 0 && (i - lastActive) > maxIntraGapPx) {
                    runs.add(HorizRun(colScanLeftPx + rStart, colScanLeftPx + lastActive))
                    rStart = -1
                    lastActive = -1
                }
            }
            if (rStart >= 0 && lastActive >= rStart) {
                runs.add(HorizRun(colScanLeftPx + rStart, colScanLeftPx + lastActive))
            }

            // Select the run aligned with the text column start (near anchorLeftPx) rather than left avatar or right icons.
            val maxStartJitterPx = maxOf(6, (estLineHPx * 1.1f).toInt())
            val alignedRun = runs.firstOrNull { run ->
                val touchesLeftMargin = run.startPx <= colScanLeftPx + 1 && colScanLeftPx == 0
                !touchesLeftMargin &&
                    run.startPx >= (anchorLeftPx - leftSlackPx) &&
                    run.startPx <= (anchorLeftPx + maxStartJitterPx * 2) &&
                    (run.endPx - run.startPx + 1) >= maxOf(bH * 3, minTextWidthPx / 2)
            } ?: continue

            // Recompute exact 1px tight ink box inside [alignedRun.startPx..alignedRun.endPx] x [bTopPx..bBottomPx].
            var minX = Int.MAX_VALUE
            var minY = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var maxY = Int.MIN_VALUE
            for (py in bTopPx..bBottomPx) {
                for (px in alignedRun.startPx..alignedRun.endPx) {
                    if (isInkPixel(pixelReader(px, py), bgRgb, bgLuma)) {
                        if (px < minX) minX = px
                        if (px > maxX) maxX = px
                        if (py < minY) minY = py
                        if (py > maxY) maxY = py
                    }
                }
            }
            if (maxX <= minX || maxY <= minY) continue
            val tightH = maxY - minY + 1
            val tightW = maxX - minX + 1
            if (tightH < minBandH || tightH > maxSingleBandH || tightW < maxOf(tightH * 3, estLineHPx * 2)) continue

            val tightNorm = clampNormalizedRect(
                pxToNormFloor(minX, widthPx),
                pxToNormFloor(minY, heightPx),
                pxToNormCeil(maxX + 1, widthPx),
                pxToNormCeil(maxY + 1, heightPx),
            ) ?: continue

            // Skip if candidate somehow overlaps primary title body.
            if (primaryTitle != null && tightNorm[1] < primaryTitle.boundsNorm[3] && tightNorm[3] <= primaryTitle.boundsNorm[3] + 2) {
                continue
            }

            val prevBottom = if (bandIdx > 0) searchTopPx + singleLineBands[bandIdx - 1].last + 1 else (searchTopPx - 2).coerceAtLeast(0)
            val nextTop = if (bandIdx + 1 < singleLineBands.size) searchTopPx + singleLineBands[bandIdx + 1].first else normYToPx(stopTopNorm)
            extractedBands.add(
                ExtractedBand(
                    topPx = minY,
                    bottomPxExcl = maxY + 1,
                    tightNorm = tightNorm,
                    prevBandBottomPx = prevBottom,
                    nextBandTopPx = nextTop,
                    hasAvatarLeftBarrierPx = (anchorLeftPx - leftSlackPx).coerceAtLeast(0),
                ),
            )
        }

        // Order extracted rows cleanly: any row overlapping an existing upper OCR candidate block first (e.g. garbled/label row),
        // then remaining single-line pixel rows in top-to-bottom order.
        val hintBlocks = upperBlocks.filter { b ->
            if (b === primaryTitle) return@filter false
            val t = b.text.trim()
            t.isNotEmpty() &&
                !TIME_BAR_REGEX.matches(t) &&
                !STATUS_BAR_REGEX.matches(t) &&
                t !in PROFILE_NON_TITLE_LABELS &&
                resolveHighConfidenceLayoutText(b, PROFILE_NON_TITLE_LABELS) == null
        }

        fun bandPriority(cand: ExtractedBand): Int {
            val cy = (cand.tightNorm[1] + cand.tightNorm[3]) / 2
            val matchingHint = hintBlocks.firstOrNull { hb ->
                cy in (hb.boundsNorm[1] - 12)..(hb.boundsNorm[3] + 12)
            } ?: return 10
            val ht = matchingHint.text.trim()
            return when {
                ht.contains("微信号") || ht.contains("WeChat", ignoreCase = true) -> 0
                WeChatInAppAccountDetector.isValidFullWechatId(ht.removePrefix("|")) -> 1
                !hasValidHighConfidence(matchingHint.confidence) -> 2
                else -> 5
            }
        }

        return extractedBands
            .sortedWith(compareBy<ExtractedBand>({ bandPriority(it) }, { it.tightNorm[1] }))
            .take(6)
            .map { band ->
                val midUpNorm = pxToNormFloor((band.topPx + band.prevBandBottomPx) / 2, heightPx)
                val midDownNorm = pxToNormCeil((band.bottomPxExcl + band.nextBandTopPx + 1) / 2, heightPx)
                val minLeftNorm = pxToNormFloor(band.hasAvatarLeftBarrierPx, widthPx)
                val safeClamp = clampNormalizedRect(
                    x1 = minOf(band.tightNorm[0], minLeftNorm),
                    y1 = minOf(band.tightNorm[1], midUpNorm),
                    x2 = maxOf(band.tightNorm[2], 980),
                    y2 = maxOf(band.tightNorm[3], midDownNorm),
                ) ?: band.tightNorm
                ProfileInkStripCandidate(
                    tightBoundsNorm = band.tightNorm,
                    safeClampNorm = safeClamp,
                )
            }
    }

    // Derive tight small multi-padding variants from actual ink line height & neighbor clearances:
    // produces (dx,dy) = (0,0), (3,0), (6,1), (8,2), (9,3) when line height ~18 norm units, never wide blobs.
    internal fun buildSmallProfilePaddingVariants(candidate: ProfileInkStripCandidate): List<IntArray> {
        val b = candidate.tightBoundsNorm
        val safe = candidate.safeClampNorm
        if (b.size != 4 || safe.size != 4) return emptyList()
        val x1 = b[0]
        val y1 = b[1]
        val x2 = b[2]
        val y2 = b[3]
        if (x2 <= x1 || y2 <= y1) return emptyList()
        val hNorm = (y2 - y1).coerceIn(8, 80)

        val pairs = listOf(
            0 to 0,
            (hNorm / 6).coerceIn(2, 5) to 0,
            (hNorm / 3).coerceIn(4, 8) to (hNorm / 14).coerceIn(1, 2),
            ((hNorm * 4) / 9).coerceIn(5, 10) to (hNorm / 9).coerceIn(1, 3),
            (hNorm / 2).coerceIn(6, 12) to (hNorm / 6).coerceIn(2, 4),
        )
        val out = ArrayList<IntArray>(pairs.size)
        for ((dx, dy) in pairs) {
            val nx1 = (x1 - dx).coerceIn(safe[0].coerceIn(0, x1), x1)
            val ny1 = (y1 - dy).coerceIn(safe[1].coerceIn(0, y1), y1)
            val nx2 = (x2 + dx).coerceIn(x2, safe[2].coerceIn(x2, 1000))
            val ny2 = (y2 + dy).coerceIn(y2, safe[3].coerceIn(y2, 1000))
            val rect = clampNormalizedRect(nx1, ny1, nx2, ny2) ?: continue
            if (out.none { prev -> prev.contentEquals(rect) }) {
                out.add(rect)
            }
        }
        return out
    }

    // Profile-only independent second-pass local line recheck using exact pixel ink bounds + small padding variants.
    // Rejects any conflict with primary/low-conf IDs, unresolved remaining candidates, interruptions, pseudo-labels, or ambiguity.
    internal fun recheckProfileId(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        readStrip: (IntArray) -> ProfileStripReadOutcome,
    ): List<OcrLineBlock> {
        if (!shouldRunProfileIdRecheckAfterSegmentation(blocks)) return blocks
        val observedPrimary = collectObservedProfileLabeledIds(blocks)
        if (observedPrimary.hasConflict) return blocks
        val candidates = extractProfileIdInkCandidatesFromPixels(
            blocks = blocks,
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = pixelReader,
        )
        if (candidates.isEmpty()) return blocks

        val primaryTitle = extractUpperProfileTitleBlock(blocks)
        val otherFieldLabels = blocks.filter { b ->
            b.boundsNorm.size == 4 && b.boundsNorm[1] in 0..760 && isOtherNonIdFieldLabel(b.text)
        }
        val nonTitlePrimaryFullTokens = blocks
            .asSequence()
            .filter { b ->
                b !== primaryTitle &&
                    b.boundsNorm.size == 4 &&
                    b.boundsNorm[1] in 0..760 &&
                    b.recheckedProfileId.isEmpty() &&
                    !isProfileNonIdText(b.text) &&
                    otherFieldLabels.none { other -> other !== b && isSameSplitLabelValueRow(other.boundsNorm, b.boundsNorm) }
            }
            .mapNotNull { b ->
                val t = b.text.trim().removePrefix("|")
                if (WeChatInAppAccountDetector.isValidFullWechatId(t)) b to t else null
            }
            .toList()

        val distinctConfirmedIds = LinkedHashSet<String>()
        val allSeenFullIdsAcrossStrips = LinkedHashSet<String>()
        var confirmedBounds: IntArray? = null
        var confirmedLine = ""
        var confirmedMinConf = 0.0f

        for (candidate in candidates) {
            val strip = candidate.tightBoundsNorm
            if (confirmedBounds != null &&
                !(strip[3] < confirmedBounds[1] || strip[1] > confirmedBounds[3])
            ) {
                continue
            }
            val variants = buildSmallProfilePaddingVariants(candidate)
            if (variants.isEmpty()) continue

            val probedIndices = LinkedHashSet<Int>()
            probedIndices.add(0)
            val firstOutcome = readStrip(variants[0])
            if (firstOutcome.interrupted) return blocks
            val firstRes = firstOutcome.result
            val firstText = firstRes?.text?.trim().orEmpty()
            if (firstRes != null && hasValidHighConfidence(firstRes.confidence) && ('\n' in firstText || '\r' in firstText)) {
                return blocks
            }
            val firstAnyConfParsedId = if (firstRes != null && firstRes.confidence.isFinite() && firstRes.confidence > 0.0f) {
                extractConfirmedProfileIdFromSingleLine(firstText)
            } else {
                null
            }
            if (firstAnyConfParsedId != null) {
                allSeenFullIdsAcrossStrips.add(firstAnyConfParsedId)
                if (allSeenFullIdsAcrossStrips.size > 1) return blocks
            }

            var resolvedFirstId: String? = null
            var resolvedFirstRes: LocalScreenOcrCapture.SecondaryLineResult? = null
            if (firstRes != null && hasValidHighConfidence(firstRes.confidence)) {
                if (firstAnyConfParsedId == null) {
                    if (WECHAT_ID_LABEL_PREFIX_REGEX.matchEntire(firstText) != null) {
                        return blocks
                    }
                    continue
                }
                resolvedFirstId = firstAnyConfParsedId
                resolvedFirstRes = firstRes
            } else {
                // If tightest (0,0) happened to miss silently (empty or low-conf), allow one small-pad retry (idx=2, e.g. (6,1))
                // before skipping non-ID rows, without repeating that index in the verification loop.
                val retryIdx = minOf(2, variants.lastIndex)
                if (retryIdx <= 0 || !probedIndices.add(retryIdx)) continue
                val retryOutcome = readStrip(variants[retryIdx])
                if (retryOutcome.interrupted) return blocks
                val retryRes = retryOutcome.result ?: continue
                val retryText = retryRes.text.trim()
                if (hasValidHighConfidence(retryRes.confidence) && ('\n' in retryText || '\r' in retryText)) {
                    return blocks
                }
                val retryAnyConfParsedId = if (retryRes.confidence.isFinite() && retryRes.confidence > 0.0f) {
                    extractConfirmedProfileIdFromSingleLine(retryText)
                } else {
                    null
                }
                if (retryAnyConfParsedId != null) {
                    allSeenFullIdsAcrossStrips.add(retryAnyConfParsedId)
                    if (allSeenFullIdsAcrossStrips.size > 1) return blocks
                }
                if (!hasValidHighConfidence(retryRes.confidence)) continue
                if (retryAnyConfParsedId == null) {
                    if (WECHAT_ID_LABEL_PREFIX_REGEX.matchEntire(retryText) != null) return blocks
                    continue
                }
                resolvedFirstId = retryAnyConfParsedId
                resolvedFirstRes = retryRes
            }

            // Reject any conflict with already observed labeled primary IDs (including low-confidence 0.6 reads).
            if (observedPrimary.allLabeledFullIds.any { it != resolvedFirstId }) {
                return blocks
            }
            // Reject any conflict with overlapping non-title primary full-ID tokens on this row.
            if (nonTitlePrimaryFullTokens.any { (b, token) ->
                    !(b.boundsNorm[3] < strip[1] || b.boundsNorm[1] > strip[3]) && token != resolvedFirstId
                }
            ) {
                return blocks
            }
            if (distinctConfirmedIds.isNotEmpty() && resolvedFirstId !in distinctConfirmedIds) {
                return blocks
            }
            if (allSeenFullIdsAcrossStrips.any { it != resolvedFirstId }) {
                return blocks
            }

            val agreedReads = mutableListOf(resolvedFirstRes.text.trim() to resolvedFirstRes.confidence)
            for (idx in 1 until variants.size) {
                if (!probedIndices.add(idx)) continue
                val padOutcome = readStrip(variants[idx])
                if (padOutcome.interrupted) return blocks
                val padRes = padOutcome.result ?: continue
                val padText = padRes.text.trim()
                if (hasValidHighConfidence(padRes.confidence) && ('\n' in padText || '\r' in padText)) {
                    return blocks
                }
                val padAnyConfParsedId = if (padRes.confidence.isFinite() && padRes.confidence > 0.0f) {
                    extractConfirmedProfileIdFromSingleLine(padText)
                } else {
                    null
                }
                if (padAnyConfParsedId != null) {
                    allSeenFullIdsAcrossStrips.add(padAnyConfParsedId)
                    if (padAnyConfParsedId != resolvedFirstId || allSeenFullIdsAcrossStrips.size > 1) {
                        return blocks
                    }
                }
                if (!hasValidHighConfidence(padRes.confidence)) continue
                if (padAnyConfParsedId == null) {
                    if (WECHAT_ID_LABEL_PREFIX_REGEX.matchEntire(padText) != null) {
                        return blocks
                    }
                    continue
                }
                agreedReads.add(padText to padRes.confidence)
            }

            val minRequiredAgreements = if (variants.size >= 4) 3 else 2
            if (agreedReads.size < minRequiredAgreements) {
                continue
            }
            distinctConfirmedIds.add(resolvedFirstId)
            if (distinctConfirmedIds.size > 1) {
                return blocks
            }
            if (confirmedBounds == null) {
                confirmedBounds = strip
                confirmedLine = agreedReads.first().first
                confirmedMinConf = agreedReads.minOf { it.second }
            }
        }

        val finalId = distinctConfirmedIds.singleOrNull() ?: return blocks
        val finalBounds = confirmedBounds ?: return blocks
        if (confirmedLine.isEmpty() || !hasValidHighConfidence(confirmedMinConf)) return blocks
        if (observedPrimary.allLabeledFullIds.any { it != finalId }) return blocks
        return blocks + OcrLineBlock(
            text = "",
            boundsNorm = finalBounds,
            confidence = 0.0f,
            secondaryText = confirmedLine,
            secondaryConfidence = confirmedMinConf,
            recheckedProfileId = finalId,
        )
    }

    internal fun meConfidenceCode(blocks: List<OcrLineBlock>): String {
        if (collectObservedMeWechatIds(blocks).hasConflict) return "ID_DISAGREEMENT"
        val row = blocks.singleOrNull { ME_TAB_WXID_REGEX.matches(it.text.trim()) } ?: return "ID_ROW_UNCLEAR"
        return when {
            hasCorroboratedTextConfidence(row, true) || row.recheckedMeId.isNotEmpty() -> "MENU_UNCLEAR"
            !isEligibleForSecondPass(row.confidence) -> "ID_INVALID_SCORE"
            meMenuRows(blocks).isEmpty() -> "ID_INCOMPLETE_LAYOUT"
            !hasValidHighConfidence(row.secondaryConfidence) -> "ID_SECOND_UNCLEAR"
            meAccount(row.secondaryText) == null -> "ID_SECOND_LABEL"
            meAccount(row.text) != meAccount(row.secondaryText) -> "ID_DISAGREEMENT"
            else -> "ID_CROP_UNCLEAR"
        }
    }

    fun verifyMeTabFromOcr(
        blocks: List<OcrLineBlock>,
        expectedWechatId: String,
    ): MeTabOcrResult {
        val expected = expectedWechatId.trim()
        if (expected.isEmpty()) {
            return MeTabOcrResult(
                ok = false,
                errorCode = "WECHAT_ID_UNCONFIGURED",
                reasonZh = "未配置绑定客服微信号，请先在灵指中填写主微信客服微信号",
            )
        }
        if (blocks.isEmpty()) {
            return MeTabOcrResult(
                ok = false,
                errorCode = "OCR_TEXT_EMPTY",
                reasonZh = "本机 OCR 未识别到屏幕文字，请确认当前位于主微信(u0)「我」页面且亮度正常",
            )
        }
        detectOcrContextBlock(blocks)?.let { (code, reason) ->
            return MeTabOcrResult(ok = false, errorCode = code, reasonZh = reason)
        }
        val hasProfileActions = blocks.any {
            (resolveHighConfidenceLayoutText(it, PROFILE_ACTION_LANDMARKS) ?: it.text.trim()) in PROFILE_ACTION_LANDMARKS ||
                (hasValidHighConfidence(it.secondaryConfidence) && it.secondaryText.trim() in PROFILE_ACTION_LANDMARKS)
        }
        if (hasProfileActions) {
            return MeTabOcrResult(
                ok = false,
                errorCode = "NOT_ME_TAB_SCREEN",
                reasonZh = "当前似在联系人资料页而非「我」页，请切到主微信右下角「我」页核验本人微信号",
            )
        }
        if (hasChatContextOcr(blocks)) {
            return MeTabOcrResult(
                ok = false,
                errorCode = "NOT_ME_TAB_SCREEN",
                reasonZh = "当前位于聊天页而非「我」页，请先打开主微信右下角「我」页核验本人微信号",
            )
        }
        if (blocks.any {
                val t = it.text.trim()
                val st = it.secondaryText.trim()
                t in NON_CHAT_PAGE_MARKERS || (hasValidHighConfidence(it.secondaryConfidence) && st in NON_CHAT_PAGE_MARKERS)
            }
        ) {
            return MeTabOcrResult(
                ok = false,
                errorCode = "NOT_ME_TAB_SCREEN",
                reasonZh = "当前位于非「我」页界面，请先切到主微信右下角「我」页核验本人微信号",
            )
        }
        val hasMeTabLandmarks = blocks.any {
            resolveHighConfidenceLayoutText(it, ME_TAB_EXCLUSIVE_LANDMARKS) != null
        } || blocks.count {
            resolveHighConfidenceLayoutText(it, ME_TAB_LANDMARKS) != null
        } >= 2
        val hasLowConfMeTabLandmarks = !hasMeTabLandmarks && (
            blocks.any { it.text.trim() in ME_TAB_EXCLUSIVE_LANDMARKS || it.secondaryText.trim() in ME_TAB_EXCLUSIVE_LANDMARKS } ||
                blocks.count { it.text.trim() in ME_TAB_LANDMARKS || it.secondaryText.trim() in ME_TAB_LANDMARKS } >= 2
            )
        val hasRightSelfBubble = blocks.any { b ->
            b.boundsNorm.size == 4 &&
                b.boundsNorm[1] in 148..859 &&
                b.text.trim() !in ME_TAB_LANDMARKS &&
                classifySide(b.boundsNorm) == ChatBubbleSide.RIGHT_SELF
        }
        if (hasRightSelfBubble && !hasMeTabLandmarks) {
            return MeTabOcrResult(
                ok = false,
                errorCode = "NOT_ME_TAB_SCREEN",
                reasonZh = "当前位于聊天页而非「我」页，请先打开主微信右下角「我」页核验本人微信号",
            )
        }

        // Order-independent frame-wide ID conflict check MUST run before matching any candidate ID.
        val observedIds = collectObservedMeWechatIds(blocks)
        if (observedIds.hasConflict) {
            return MeTabOcrResult(
                ok = false,
                errorCode = "OCR_LOW_CONFIDENCE",
                reasonZh = "微信「我」页检测到互相冲突的微信号识别结果，请保持画面清晰后重试",
            )
        }

        val observed = observedIds.corroboratedIds.singleOrNull()
        if (observed != null) {
            if (observed != expected) {
                return MeTabOcrResult(
                    ok = false,
                    observedWechatId = observed,
                    errorCode = "IN_APP_ACCOUNT_SWITCHED",
                    reasonZh = "识别到当前微信账号为「$observed」，与绑定客服微信号「$expected」不符，已阻断",
                )
            }
            if (!hasMeTabLandmarks) {
                return MeTabOcrResult(
                    ok = false,
                    errorCode = if (hasLowConfMeTabLandmarks) "OCR_LOW_CONFIDENCE" else "OCR_ME_TAB_NOT_FOUND",
                    reasonZh = if (hasLowConfMeTabLandmarks) {
                        "微信「我」页结构栏识字置信度不足，请保持画面清晰后重试"
                    } else {
                        "未在屏幕识别到微信「我」页结构栏（服务/设置等），保持未核验状态"
                    },
                )
            }
            return MeTabOcrResult(ok = true, observedWechatId = observed)
        }

        if (observedIds.sawLowConfidenceCandidate) {
            return MeTabOcrResult(
                ok = false,
                errorCode = "OCR_LOW_CONFIDENCE",
                reasonZh = "主微信「微信号」识字置信度不足或结果异常，请保持画面清晰后在「我」页重试",
            )
        }

        return MeTabOcrResult(
            ok = false,
            errorCode = "OCR_ME_TAB_NOT_FOUND",
            reasonZh = "未在屏幕上部识别到「微信号：$expected」，请打开主微信(u0)右下角「我」页后重试",
        )
    }

    fun detectPrivateChatFromOcr(blocks: List<OcrLineBlock>): PrivateChatAnchorResult {
        if (blocks.isEmpty()) {
            return PrivateChatAnchorResult(
                isPrivateChat = false,
                errorCode = "OCR_TEXT_EMPTY",
                reasonZh = "本机识字未读取到屏幕内容，请确认位于主微信单人私聊窗口",
            )
        }
        detectOcrContextBlock(blocks)?.let { (code, reason) ->
            return PrivateChatAnchorResult(isPrivateChat = false, errorCode = code, reasonZh = reason)
        }
        val measuredInputBarTopNorm = resolveMeasuredInputBarTopNorm(blocks)
        detectNonPrivateChatOcrReason(
            blocks,
            requiredTargetName = null,
            measuredInputBarTopNorm = measuredInputBarTopNorm,
        )?.let { (code, reason) ->
            return PrivateChatAnchorResult(isPrivateChat = false, errorCode = code, reasonZh = reason)
        }
        val clustered = clusterOcrLineBoxes(
            blocks = blocks,
            measuredInputBarTopNorm = measuredInputBarTopNorm,
        )
        val parsed = parseVisiblePrivateChat(
            boxes = clustered.boxes,
            requiredTargetName = null,
            hasUncertainInboundBoundary = clustered.hasUncertainInboundBoundary,
            measuredInputBarTopNorm = measuredInputBarTopNorm,
        )
        if (!parsed.ok) {
            return PrivateChatAnchorResult(
                isPrivateChat = false,
                chatTitle = parsed.observedHeaderTitle,
                isGroup = parsed.isGroupDetected,
                errorCode = parsed.errorCode,
                reasonZh = parsed.errorReasonZh,
            )
        }
        val inboundTexts = mutableListOf<String>()
        var observedPairingCode = ""
        var hasCorroboratedTimeBarAbove = false
        for (item in parsed.items) {
            if (item.side == ChatBubbleSide.CENTER_SYSTEM && item.hasCorroboratedConfidence &&
                TIME_BAR_REGEX.matches(item.text.trim())
            ) {
                hasCorroboratedTimeBarAbove = true
            }
            if (item.side != ChatBubbleSide.LEFT_INBOUND) continue
            if (!item.hasCorroboratedConfidence) continue
            inboundTexts.add(item.text)
            // GuardEngine still strictly compares the extracted code against flow.pairingCode. Ambiguous centered
            // timestamps above (e.g. "BE 23:47") must not erase a corroborated left-bubble pairing code, provided the
            // bubble sits below a corroborated time bar and there is no uncertain inbound boundary.
            if (!parsed.hasUncertainInboundBoundary &&
                (!parsed.hasUncertainNoticeOrBubble || hasCorroboratedTimeBarAbove)
            ) {
                val code = WeChatInAppAccountDetector.parsePairingCode(item.text)
                if (code != null) {
                    observedPairingCode = code
                }
            }
        }
        return PrivateChatAnchorResult(
            isPrivateChat = true,
            chatTitle = parsed.observedHeaderTitle,
            isGroup = false,
            inboundTexts = inboundTexts,
            inboundPairingCode = observedPairingCode,
        )
    }

    fun parseVisiblePrivateChatFromOcr(
        blocks: List<OcrLineBlock>,
        requiredTargetName: String? = null,
        conservativeManagerMode: Boolean = false,
    ): ParsedPrivateChatScreen {
        if (blocks.isEmpty()) {
            return ParsedPrivateChatScreen(
                ok = false,
                errorCode = "OCR_TEXT_EMPTY",
                errorReasonZh = "本机识字未识别到聊天内容",
            )
        }
        detectOcrContextBlock(blocks)?.let { (code, reason) ->
            return ParsedPrivateChatScreen(ok = false, errorCode = code, errorReasonZh = reason)
        }
        val measuredInputBarTopNorm = resolveMeasuredInputBarTopNorm(blocks)
        detectNonPrivateChatOcrReason(
            blocks,
            requiredTargetName = requiredTargetName,
            measuredInputBarTopNorm = measuredInputBarTopNorm,
        )?.let { (code, reason) ->
            return ParsedPrivateChatScreen(
                ok = false,
                errorCode = code,
                errorReasonZh = reason,
            )
        }
        val clustered = clusterOcrLineBoxes(
            blocks = blocks,
            conservativeManagerMode = conservativeManagerMode,
            measuredInputBarTopNorm = measuredInputBarTopNorm,
        )
        return parseVisiblePrivateChat(
            boxes = clustered.boxes,
            requiredTargetName = requiredTargetName,
            hasUncertainInboundBoundary = clustered.hasUncertainInboundBoundary,
            measuredInputBarTopNorm = measuredInputBarTopNorm,
        )
    }

    private fun detectNonPrivateChatOcrReason(
        blocks: List<OcrLineBlock>,
        requiredTargetName: String?,
        measuredInputBarTopNorm: Int? = null,
    ): Pair<String, String>? {
        val hasChatInputChrome = hasChatContextOcr(blocks)
        val bottomTabCount = blocks.count { b ->
            b.boundsNorm.size == 4 && b.boundsNorm[1] >= 860 && b.text.trim() in setOf("微信", "通讯录", "发现", "我")
        }
        if (bottomTabCount >= 2) {
            return "NOT_IN_PRIVATE_CHAT" to "当前位于微信主页底栏而非私聊窗口，请打开目标单人私聊"
        }

        val headerBlocks = blocks.filter { b ->
            if (b.boundsNorm.size != 4) return@filter false
            val t = b.text.trim()
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            val cx = (b.boundsNorm[0] + b.boundsNorm[2]) / 2
            t.isNotEmpty() && cy in 25..148 && cx in 100..875 &&
                !isTopLeftBackUnreadBadge(t, cx) &&
                t !in NON_HEADER_LABELS &&
                !TIME_BAR_REGEX.matches(t) &&
                !STATUS_BAR_REGEX.matches(t)
        }
        val nonChatHeaderHit = headerBlocks.any { h ->
            val t = h.text.trim()
            t in NON_CHAT_HEADER_TITLES &&
                (requiredTargetName == null || !hasChatInputChrome || normalizeTitle(t) != normalizeTitle(requiredTargetName))
        }
        if (nonChatHeaderHit) {
            return "NOT_IN_PRIVATE_CHAT" to "当前页面已离开单人私聊窗口，请回到已核验私聊页"
        }

        val hasMeWxidHeader = blocks.any { b ->
            b.boundsNorm.size == 4 && b.boundsNorm[1] <= 560 &&
                (ME_TAB_WXID_REGEX.containsMatchIn(b.text.trim()) || WECHAT_ID_LABEL_PREFIX_REGEX.matches(b.text.trim()))
        }
        if (!hasChatInputChrome && hasMeWxidHeader) {
            return "NOT_IN_PRIVATE_CHAT" to "当前处于微信「我」或资料页，请打开目标单人私聊窗口"
        }

        val ocrInputTopY = findOcrInputTopNormFromBlocks(blocks, measuredInputBarTopNorm)
        val maxBubbleY = computeCredibleMaxMessageBottomNorm(measuredInputBarTopNorm, ocrInputTopY)
        fun isMessageAreaBubble(b: OcrLineBlock): Boolean {
            if (b.boundsNorm.size != 4) return false
            if (b.boundsNorm[1] < 148 || b.boundsNorm[3] > maxBubbleY) return false
            val side = classifySide(b.boundsNorm)
            return side == ChatBubbleSide.LEFT_INBOUND || side == ChatBubbleSide.RIGHT_SELF
        }

        val profileHits = blocks.filter {
            (resolveHighConfidenceLayoutText(it, PROFILE_ACTION_LANDMARKS) ?: it.text.trim()) in PROFILE_ACTION_LANDMARKS
        }
        if (profileHits.isNotEmpty()) {
            val hasNonBubbleProfile = profileHits.any { !isMessageAreaBubble(it) }
            val hasExplicitProfileAction = !hasChatInputChrome && profileHits.any {
                (resolveHighConfidenceLayoutText(it, PROFILE_ACTION_LANDMARKS) ?: it.text.trim()) in setOf(
                    "朋友权限",
                    "设置备注和标签",
                    "添加到通讯录",
                    "Friend Permissions",
                    "Set Remark and Tags",
                    "Add to Contacts",
                )
            }
            if (hasNonBubbleProfile || hasExplicitProfileAction || (!hasChatInputChrome && profileHits.size >= 2)) {
                return "NOT_IN_PRIVATE_CHAT" to "当前处于联系人资料页而非私聊窗口，请先打开对方单人私聊"
            }
        }

        val nonChatHits = blocks.filter { it.text.trim() in NON_CHAT_PAGE_MARKERS }
        if (nonChatHits.isNotEmpty()) {
            val hasNonBubbleMarker = nonChatHits.any { !isMessageAreaBubble(it) }
            if (hasNonBubbleMarker || (!hasChatInputChrome && (nonChatHits.size >= 2 || headerBlocks.isEmpty()))) {
                return "NOT_IN_PRIVATE_CHAT" to "当前不是私聊消息窗口，请直达目标联系人单聊页面"
            }
        }

        val meHits = blocks.filter { it.text.trim() in ME_TAB_LANDMARKS }
        if (meHits.isNotEmpty()) {
            val hasNonBubbleMeHit = meHits.any { !isMessageAreaBubble(it) }
            if (hasNonBubbleMeHit) {
                return "NOT_IN_PRIVATE_CHAT" to "当前处于微信「我」或设置页，请打开目标单人私聊窗口"
            }
            if (!hasChatInputChrome) {
                val meExclusiveCount = meHits.count { it.text.trim() in ME_TAB_EXCLUSIVE_LANDMARKS }
                val hasRegularChatBubble = blocks.any { b -> isMessageAreaBubble(b) && b.text.trim() !in ME_TAB_LANDMARKS }
                if (headerBlocks.isEmpty() || meExclusiveCount >= 2 || (meHits.size >= 2 && !hasRegularChatBubble)) {
                    return "NOT_IN_PRIVATE_CHAT" to "当前处于微信「我」或设置页，请打开目标单人私聊窗口"
                }
            }
        }

        return null
    }

    fun detectContactProfileFromOcr(
        blocks: List<OcrLineBlock>,
        ownWechatId: String,
    ): ContactProfileCheckResult {
        if (blocks.isEmpty()) {
            return ContactProfileCheckResult(
                found = false,
                errorCode = "OCR_TEXT_EMPTY",
                reasonZh = "本机识字未读取到屏幕内容，请确认位于联系人资料页",
            )
        }
        detectOcrContextBlock(blocks)?.let { (code, reason) ->
            return ContactProfileCheckResult(found = false, errorCode = code, reasonZh = reason)
        }
        val hasMeExclusive = blocks.any { it.text.trim() in ME_TAB_EXCLUSIVE_LANDMARKS }
        if (hasMeExclusive) {
            return ContactProfileCheckResult(
                found = false,
                errorCode = "NOT_CONTACT_PROFILE_PAGE",
                reasonZh = "当前位于「我」页面而非联系人个人资料页，请打开对方资料页",
            )
        }
        if (hasChatContextOcr(blocks)) {
            return ContactProfileCheckResult(
                found = false,
                errorCode = "NOT_CONTACT_PROFILE_PAGE",
                reasonZh = "当前位于聊天窗口，请点击对方头像进入个人资料页（可见微信号）",
            )
        }
        val rawProfileLandmark = blocks.any {
            val t = it.text.trim()
            val st = it.secondaryText.trim()
            t in PROFILE_ACTION_LANDMARKS || st in PROFILE_ACTION_LANDMARKS
        }
        val hasProfileLandmark = blocks.any {
            resolveHighConfidenceLayoutText(it, PROFILE_ACTION_LANDMARKS) != null
        }
        if (!hasProfileLandmark) {
            if (rawProfileLandmark) {
                return ContactProfileCheckResult(
                    found = false,
                    errorCode = "OCR_LOW_CONFIDENCE",
                    reasonZh = "联系人资料页结构按钮识字置信度不足，请保持画面清晰后重试",
                )
            }
            return ContactProfileCheckResult(
                found = false,
                errorCode = "NOT_CONTACT_PROFILE_PAGE",
                reasonZh = "未检测到联系人个人资料页特征（发消息/朋友权限/设置备注等）",
            )
        }

        var extractedNickname = ""
        for (b in blocks) {
            if (b.boundsNorm.size != 4) continue
            val candidate = b.text.trim()
            if (candidate.isEmpty()) continue
            val nickMatch = NICKNAME_LINE_REGEX.matchEntire(candidate)
            if (nickMatch != null && extractedNickname.isEmpty() && hasCorroboratedTextConfidence(b)) {
                extractedNickname = nickMatch.groupValues[1].trim()
            }
        }

        val idRes = resolveProfileIdFromOcr(blocks)
        val observedIds = idRes.observed
        val sawWechatLabel = observedIds.sawWechatLabel || idRes.fromRecheck
        val incompleteWechatId = observedIds.sawIncompleteLabelOrSplit
        val lowConfidenceWechatId = idRes.effectiveLowConfidence
        if (observedIds.hasConflict) {
            return ContactProfileCheckResult(
                found = false,
                errorCode = "OCR_LOW_CONFIDENCE",
                reasonZh = "联系人资料页检测到互相冲突的微信号识别结果，请保持画面清晰后重试",
            )
        }
        val extractedId = idRes.extractedId

        if (!sawWechatLabel && extractedId.isEmpty()) {
            return ContactProfileCheckResult(
                found = false,
                errorCode = "CONTACT_WECHAT_ID_LABEL_MISSING",
                reasonZh = "资料页未识别到「微信号」标签（严禁以昵称或备注代替稳定身份）",
            )
        }
        if (extractedId.isEmpty()) {
            if (lowConfidenceWechatId) {
                return ContactProfileCheckResult(
                    found = false,
                    errorCode = "OCR_LOW_CONFIDENCE",
                    reasonZh = "联系人资料页「微信号」识字置信度不足或结果异常，请保持画面清晰后重试",
                )
            }
            return ContactProfileCheckResult(
                found = false,
                errorCode = if (incompleteWechatId) "CONTACT_WECHAT_ID_INCOMPLETE" else "CONTACT_WECHAT_ID_UNOBSERVABLE",
                reasonZh = "检测到「微信号」标签但号码不完整、被遮挡或未公开，保持未验证状态",
            )
        }
        val ownClean = ownWechatId.trim()
        if (ownClean.isNotEmpty() && extractedId == ownClean) {
            return ContactProfileCheckResult(
                found = false,
                wechatId = extractedId,
                isOwnAccount = true,
                errorCode = "CONTACT_IS_SELF_ACCOUNT",
                reasonZh = "当前资料页微信号（$extractedId）为客服自身账号，不可作为对方联系人证据",
            )
        }

        val titleCandidates = blocks.filter { b ->
            isProfileDisplayTitleCandidateLine(b, blocks) && b.text.trim() != extractedId
        }
        val topTitleBlock = titleCandidates.minByOrNull { it.boundsNorm[1] }
        val titleState = resolveProfileTitleRecheckState(blocks)
        if (titleState == ProfileTitleRecheckState.TITLE_CONFLICT) {
            val topCleanSecondary = topTitleBlock?.takeIf {
                hasValidHighConfidence(it.secondaryConfidence) &&
                    it.secondaryText.trim().isNotEmpty() &&
                    it.profileTitleRecheckState != ProfileTitleRecheckState.TITLE_CONFLICT.name
            }?.secondaryText?.trim()
            if (topCleanSecondary.isNullOrEmpty()) {
                return ContactProfileCheckResult(
                    found = false,
                    wechatId = extractedId,
                    errorCode = "OCR_LOW_CONFIDENCE",
                    reasonZh = "联系人资料页名称复核结果存在冲突，请保持画面清晰后重试",
                )
            }
        }
        val displayTitle = if (topTitleBlock != null &&
            topTitleBlock.profileTitleRecheckState == ProfileTitleRecheckState.CONFIRMED.name &&
            topTitleBlock.recheckedProfileTitle.isNotEmpty()
        ) {
            topTitleBlock.recheckedProfileTitle.trim()
        } else if (topTitleBlock != null &&
            (hasCorroboratedTextConfidence(topTitleBlock) ||
                topTitleBlock.mlkitCropCorroborated ||
                hasValidHighConfidence(topTitleBlock.secondaryConfidence))
        ) {
            resolveProfileTitleTextFromBlock(topTitleBlock)
        } else {
            titleCandidates
                .filter { hasCorroboratedTextConfidence(it) }
                .minByOrNull { it.boundsNorm[1] }
                ?.let { b -> b.text.trim().takeIf { b.confidence >= 0.70f || b.mlkitCropCorroborated } ?: b.secondaryText.trim() }
                .orEmpty()
                .ifEmpty {
                    titleCandidates
                        .filter { hasValidHighConfidence(it.secondaryConfidence) }
                        .minByOrNull { it.boundsNorm[1] }
                        ?.secondaryText?.trim()
                        .orEmpty()
                }
        }

        if (displayTitle.isEmpty()) {
            if (titleCandidates.isNotEmpty()) {
                return ContactProfileCheckResult(
                    found = false,
                    wechatId = extractedId,
                    errorCode = "OCR_LOW_CONFIDENCE",
                    reasonZh = "联系人资料页名称识字置信度不足，请保持画面清晰后重试",
                )
            }
            return ContactProfileCheckResult(
                found = false,
                wechatId = extractedId,
                errorCode = "CONTACT_DISPLAY_NAME_MISSING",
                reasonZh = "资料页缺少可见联系人名称，无法与私聊窗口核对一致",
            )
        }

        return ContactProfileCheckResult(
            found = true,
            wechatId = extractedId,
            displayTitle = displayTitle,
            nickname = extractedNickname,
        )
    }

    fun verifyAndExtractFromA11y(
        input: WindowObservationInput,
        targetCustomerName: String,
        guardDecision: GuardDecision,
        expectedWechatId: String,
        alreadyCapturedKeys: Set<String> = emptySet(),
        verifiedContact: VerifiedContactSession? = null,
        priorViewportsByScope: Map<String, List<List<BackfillContextItem>>> = emptyMap(),
        maxWireFrameBytes: Int = WECHAT_MAX_EVENT_FRAME_BYTES,
        bindingSnapshot: WeChatBindingSnapshot = WeChatBindingSnapshot(),
    ): ChatBackfillExtractResult {
        val target = targetCustomerName.trim()
        bindingSnapshot.validationError()?.let { (code, reason) ->
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = code,
                errorReasonZh = reason,
                targetCustomerName = target,
                sourceMode = "real_device_a11y",
                verifiedWechatId = guardDecision.observedWechatId.ifBlank { expectedWechatId.trim() },
                subscriptionId = bindingSnapshot.cleanSubscriptionId,
                bindingVersion = bindingSnapshot.validBindingVersion,
                managedProfileActive = bindingSnapshot.managedProfileActive,
            )
        }
        val preErr = checkCommonPreconditions(
            pkg = input.pkg,
            windowTitle = input.windowTitle,
            osWindowUserMatchPrimary = input.osWindowUserMatchPrimary,
            activity = input.activity,
            nodes = input.nodes,
            targetCustomerName = target,
            guardDecision = guardDecision,
            expectedWechatId = expectedWechatId,
            sourceMode = "real_device_a11y",
            visibleWindows = input.visibleWindows,
        )
        if (preErr != null) return preErr

        if (!WeChatInAppAccountDetector.hasReadableUiNodes(input.nodes)) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "A11Y_NODES_EMPTY",
                errorReasonZh = "当前微信窗口无障碍节点为空（一加 Android 16 常见系统限制），请改用「单次同意 OCR 补收」读取可见单聊",
                targetCustomerName = target,
                sourceMode = "real_device_a11y",
                verifiedWechatId = guardDecision.observedWechatId,
            )
        }

        val chatElements = nodesToVisibleBoxes(input.nodes)

        return extractVerifiedInbound(
            boxes = chatElements,
            targetCustomerName = target,
            verifiedWechatId = guardDecision.observedWechatId.ifBlank { expectedWechatId.trim() },
            sourceMode = "real_device_a11y",
            alreadyCapturedKeys = alreadyCapturedKeys,
            rawNodes = input.nodes,
            verifiedContact = verifiedContact,
            priorViewportsByScope = priorViewportsByScope,
            maxWireFrameBytes = maxWireFrameBytes,
            bindingSnapshot = bindingSnapshot,
        )
    }

    fun parseVisiblePrivateChatFromNodes(
        nodes: List<UiNodeSummary>,
        requiredTargetName: String? = null,
    ): ParsedPrivateChatScreen {
        return parseVisiblePrivateChat(
            boxes = nodesToVisibleBoxes(nodes),
            requiredTargetName = requiredTargetName,
            rawNodes = nodes,
        )
    }

    private fun nodesToVisibleBoxes(nodes: List<UiNodeSummary>): List<VisibleTextBox> {
        return nodes.mapNotNull { n ->
            val rawText = n.text.trim().ifBlank { n.desc.trim() }
            if (rawText.isEmpty() || n.bounds.size != 4) return@mapNotNull null
            if (n.flags.contains("editable")) return@mapNotNull null
            if (n.bounds[2] <= n.bounds[0] || n.bounds[3] <= n.bounds[1]) return@mapNotNull null
            val isAvatarImage = n.cls.endsWith("ImageView") &&
                n.text.isBlank() &&
                (
                    rawText == "头像" ||
                        rawText.endsWith("头像") ||
                        rawText.equals("avatar", ignoreCase = true) ||
                        (n.bounds[2] <= 140 && (n.bounds[2] - n.bounds[0]) <= 130)
                    )
            if (isAvatarImage) return@mapNotNull null
            VisibleTextBox(
                text = rawText,
                cls = n.cls,
                bounds = n.bounds,
                fromEditable = n.flags.contains("editable"),
                res = n.res,
                win = n.win,
            )
        }
    }

    fun verifyAndExtractFromOcr(
        ocrBlocks: List<OcrLineBlock>,
        targetCustomerName: String,
        guardDecision: GuardDecision,
        expectedWechatId: String,
        pkgHint: String = WECHAT_PACKAGE,
        windowTitleHint: String = "",
        osWindowUserMatchPrimary: Boolean? = null,
        alreadyCapturedKeys: Set<String> = emptySet(),
        conservativeManagerMode: Boolean = false,
        verifiedContact: VerifiedContactSession? = null,
        priorViewportsByScope: Map<String, List<List<BackfillContextItem>>> = emptyMap(),
        visibleWindows: List<VisibleWindowMeta> = emptyList(),
        bindingSnapshot: WeChatBindingSnapshot = WeChatBindingSnapshot(),
    ): ChatBackfillExtractResult {
        val target = targetCustomerName.trim()
        bindingSnapshot.validationError()?.let { (code, reason) ->
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = code,
                errorReasonZh = reason,
                targetCustomerName = target,
                sourceMode = "real_device_ocr",
                verifiedWechatId = guardDecision.observedWechatId.ifBlank { expectedWechatId.trim() },
                subscriptionId = bindingSnapshot.cleanSubscriptionId,
                bindingVersion = bindingSnapshot.validBindingVersion,
                managedProfileActive = bindingSnapshot.managedProfileActive,
            )
        }
        val preErr = checkCommonPreconditions(
            pkg = pkgHint,
            windowTitle = windowTitleHint,
            osWindowUserMatchPrimary = osWindowUserMatchPrimary,
            activity = "",
            nodes = emptyList(),
            targetCustomerName = target,
            guardDecision = guardDecision,
            expectedWechatId = expectedWechatId,
            sourceMode = "real_device_ocr",
            visibleWindows = visibleWindows,
        )
        if (preErr != null) return preErr

        if (ocrBlocks.isEmpty()) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "OCR_TEXT_EMPTY",
                errorReasonZh = "单次屏幕识别未提取到文字（可能处于熄屏、隐私遮罩或画面加载中）",
                targetCustomerName = target,
                sourceMode = "real_device_ocr",
                verifiedWechatId = guardDecision.observedWechatId.ifBlank { expectedWechatId.trim() },
            )
        }
        detectOcrContextBlock(ocrBlocks)?.let { (code, reason) ->
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = code,
                errorReasonZh = reason,
                targetCustomerName = target,
                sourceMode = "real_device_ocr",
                verifiedWechatId = guardDecision.observedWechatId.ifBlank { expectedWechatId.trim() },
            )
        }

        val measuredInputBarTopNorm = resolveMeasuredInputBarTopNorm(ocrBlocks)
        val clustered = clusterOcrLineBoxes(
            blocks = ocrBlocks,
            conservativeManagerMode = conservativeManagerMode,
            measuredInputBarTopNorm = measuredInputBarTopNorm,
        )
        if (conservativeManagerMode && clustered.hasUncertainInboundBoundary) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "OCR_BUBBLE_BOUNDARY_UNCERTAIN",
                errorReasonZh = "检测到相邻经理指令缺少气泡边界结构证据，已保守中止合并与提取",
                targetCustomerName = target,
                sourceMode = "real_device_ocr",
                verifiedWechatId = guardDecision.observedWechatId.ifBlank { expectedWechatId.trim() },
            )
        }
        return extractVerifiedInbound(
            boxes = clustered.boxes,
            targetCustomerName = target,
            verifiedWechatId = guardDecision.observedWechatId.ifBlank { expectedWechatId.trim() },
            sourceMode = "real_device_ocr",
            alreadyCapturedKeys = alreadyCapturedKeys,
            hasUncertainInboundBoundary = clustered.hasUncertainInboundBoundary,
            conservativeManagerMode = conservativeManagerMode,
            verifiedContact = verifiedContact,
            priorViewportsByScope = priorViewportsByScope,
            bindingSnapshot = bindingSnapshot,
            measuredInputBarTopNorm = measuredInputBarTopNorm,
        )
    }

    private fun checkCommonPreconditions(
        pkg: String,
        windowTitle: String,
        osWindowUserMatchPrimary: Boolean?,
        activity: String,
        nodes: List<UiNodeSummary>,
        targetCustomerName: String,
        guardDecision: GuardDecision,
        expectedWechatId: String,
        sourceMode: String,
        visibleWindows: List<VisibleWindowMeta> = emptyList(),
    ): ChatBackfillExtractResult? {
        if (visibleWindows.isNotEmpty()) {
            val hasClone = visibleWindows.any { w ->
                val isWx = WeChatInAppAccountDetector.isWeChatPackage(w.pkg)
                val unknown = !w.rootReadable || w.pkg.isBlank()
                w.osWindowUserMatchPrimary == false ||
                    ((isWx || unknown) && WeChatInAppAccountDetector.hasCloneTitleMarker(w.windowTitle))
            }
            if (hasClone) {
                return ChatBackfillExtractResult(
                    ok = false,
                    errorCode = "CLONE_WINDOW_FORBIDDEN",
                    errorReasonZh = "检测到分身微信 B 窗口可见，已禁止读取与采集",
                    targetCustomerName = targetCustomerName,
                    sourceMode = sourceMode,
                )
            }
            val wechatWins = visibleWindows.filter { w ->
                WeChatInAppAccountDetector.isWeChatPackage(w.pkg) ||
                    ((!w.rootReadable || w.pkg.isBlank()) && WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(w.windowTitle))
            }
            val unknownWins = visibleWindows.filter { !it.rootReadable || it.pkg.isBlank() }
            if (unknownWins.isNotEmpty() || wechatWins.size != 1 || visibleWindows.size != 1) {
                return ChatBackfillExtractResult(
                    ok = false,
                    errorCode = "WECHAT_SOURCE_UNKNOWN",
                    errorReasonZh = "检测到多窗口或身份不明窗口与微信同时可见，已禁止采集",
                    targetCustomerName = targetCustomerName,
                    sourceMode = sourceMode,
                )
            }
        }
        if (expectedWechatId.trim().isEmpty()) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "WECHAT_ID_UNCONFIGURED",
                errorReasonZh = "未配置绑定客服微信号（仅凭昵称不可核验主微信身份）",
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
            )
        }

        if (targetCustomerName.isEmpty() || targetCustomerName in setOf("微信", "WeChat")) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "TARGET_CUSTOMER_REQUIRED",
                errorReasonZh = "请先在灵指中指定单个私聊客户昵称或备注，禁止无目标全量扫屏",
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
            )
        }

        if (isGroupHeaderTitle(targetCustomerName)) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "GROUP_CHAT_FORBIDDEN",
                errorReasonZh = "目标名称包含群聊人数或群特征，已拒绝补收群聊内容",
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
                isGroupDetected = true,
            )
        }

        if (!WeChatInAppAccountDetector.isWeChatPackage(pkg)) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "NOT_IN_WECHAT",
                errorReasonZh = "当前前台不是微信窗口（pkg=${pkg.ifBlank { "未知" }}），请在主微信(u0)打开指定单聊后再触发补收",
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
            )
        }

        if (osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(windowTitle) ||
            guardDecision.source == WeChatWindowSource.CLONE_B
        ) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "CLONE_WINDOW_FORBIDDEN",
                errorReasonZh = "检测到当前处于经理分身微信 B（u999），已禁止读取与采集",
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
            )
        }

        if (guardDecision.source == WeChatWindowSource.DUAL_APP_CHOOSER ||
            WeChatInAppAccountDetector.isDualAppChooser(nodes)
        ) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "DUAL_APP_CHOOSER_ACTIVE",
                errorReasonZh = "当前处于双开选择弹窗，无法确定为主微信(u0)，已阻断补收",
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
            )
        }

        if (guardDecision.errorCode == "IN_APP_ACCOUNT_SWITCHED" ||
            guardDecision.errorCode == "IN_APP_ACCOUNT_SWITCH_UI" ||
            WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(activity, nodes)
        ) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "IN_APP_ACCOUNT_SWITCHED",
                errorReasonZh = guardDecision.reasonZh.ifBlank { "检测到微信切换账号/登录界面或微信号不符，已阻断补收" },
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
            )
        }

        if (!guardDecision.allowed ||
            guardDecision.source != WeChatWindowSource.PRIMARY_VERIFIED ||
            !guardDecision.inAppAccountVerified ||
            guardDecision.observedWechatId != expectedWechatId.trim()
        ) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "WECHAT_PRIMARY_UNVERIFIED",
                errorReasonZh = "缺少有效的主微信(u0)「我」页微信号核验凭证，请先在主微信(u0)「我」页完成核验后再进入该客户单聊补收",
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
            )
        }

        return null
    }

    private data class VisibleTextBox(
        val text: String,
        val cls: String,
        val bounds: IntArray,
        val fromEditable: Boolean = false,
        val confidence: Float = 1.0f,
        val bubbleId: String = "",
        val bubbleBoundsNorm: IntArray? = null,
        val hasBubbleContainerProof: Boolean = false,
        val res: String = "",
        val win: String = "app",
        val isHighConfidenceText: Boolean = hasValidHighConfidence(confidence),
        val provenBubbleSide: Int = 0,
        val secondaryText: String = "",
        val secondaryConfidence: Float = 0f,
        val anchorPrimaryText: String = "",
    )

    private data class OcrClusterResult(
        val boxes: List<VisibleTextBox>,
        val hasUncertainInboundBoundary: Boolean = false,
    )

    private fun isNavigationControlBox(box: VisibleTextBox): Boolean {
        val clean = box.text.trim()
        if (clean !in NON_MESSAGE_CHROME) return false
        if (box.fromEditable) return true
        if (box.win.isNotEmpty() && box.win != "app") return true
        val clsLower = box.cls.lowercase()
        if (clsLower.endsWith("button") ||
            clsLower.endsWith("imagebutton") ||
            clsLower.endsWith("imageview") ||
            clsLower.endsWith("edittext") ||
            clsLower.contains("tab") ||
            clsLower.contains("toolbar") ||
            clsLower.contains("navigation") ||
            clsLower.contains("actionbar")
        ) {
            return true
        }
        val resLower = box.res.lowercase()
        if (resLower.contains("tab") ||
            resLower.contains("nav") ||
            resLower.contains("toolbar") ||
            resLower.contains("action_bar") ||
            resLower.contains("actionbar") ||
            resLower.contains("search") ||
            resLower.contains("back") ||
            resLower.contains("send") ||
            resLower.contains("voice") ||
            resLower.contains("emoji") ||
            resLower.contains("footer") ||
            resLower.contains("bottom")
        ) {
            return true
        }
        return false
    }

    private fun isNavigationChromeBox(box: VisibleTextBox, maxBubbleY: Int = 870): Boolean {
        val clean = box.text.trim()
        if (clean !in NON_MESSAGE_CHROME) return false
        if (box.bounds.size != 4) return true
        if (box.bounds[1] < 148 || box.bounds[3] > maxBubbleY || box.bounds[1] >= maxOf(860, maxBubbleY)) return true
        if (isNavigationControlBox(box)) return true
        if (box.hasBubbleContainerProof) return false
        val side = classifySide(box.bounds)
        return side != ChatBubbleSide.LEFT_INBOUND && side != ChatBubbleSide.RIGHT_SELF
    }

    private val INPUT_BAR_OCR_CHROME_LABELS = CHAT_INPUT_OCR_CHROME + "输入消息"

    private fun isInputChromeAnchorBox(
        box: VisibleTextBox,
        measuredInputBarTopNorm: Int? = null,
    ): Boolean {
        if (box.bounds.size != 4 || box.bounds[1] < 520) return false
        if (box.fromEditable) return true
        fun normalizeChrome(s: String): String = s.trim().trim { it in "|!！。.,，、·-_~（）()[]【】" }.replace(" ", "")
        val cleanNorm = normalizeChrome(box.text)
        val secNorm = normalizeChrome(box.secondaryText)
        val isChromeText = { n: String ->
            n in setOf("发送", "send", "按住说话", "可按住说话", "按住转文字", "可按住转文字", "切换到按住说话", "切换到键盘")
        }
        if (!isChromeText(cleanNorm) && !isChromeText(secNorm)) return false
        if (isNavigationControlBox(box)) return true
        if (box.hasBubbleContainerProof) return false
        val isSendLabel = cleanNorm == "发送" || cleanNorm.equals("send", ignoreCase = true)
        if (measuredInputBarTopNorm != null) {
            if (box.bounds[1] < measuredInputBarTopNorm - 12) return false
            return !isSendLabel || box.bounds[0] >= 750
        }
        if (box.bounds[1] < 850) return false
        return !isSendLabel || box.bounds[0] >= 750
    }

    private fun isBubbleStructureBox(box: VisibleTextBox): Boolean {
        if (box.hasBubbleContainerProof) return true
        val resLower = box.res.lowercase()
        return resLower.contains("bubble") ||
            resLower.contains("chatting_content") ||
            resLower.contains("msg_content")
    }

    private fun isStructuredSystemNoticeText(raw: String): Boolean {
        val clean = raw.trim()
        if (clean.isEmpty()) return false
        if (clean == "以上是打招呼的内容") return true
        if (clean.startsWith("你已添加了") || clean.startsWith("你们已成为好友")) return true
        if (SYSTEM_DIVIDER_NEW_MSG_REGEX.matches(clean)) return true
        if (SYSTEM_PAYMENT_RECEIVED_REGEX.matches(clean)) return true
        if (SYSTEM_RECALLED_REGEX.matches(clean)) return true
        if (SYSTEM_FRIEND_VERIFY_REGEX.matches(clean)) return true
        if (SYSTEM_TICKLE_REGEX.matches(clean) &&
            !clean.contains('，') &&
            !clean.contains(',') &&
            !clean.contains('。') &&
            !clean.contains('？') &&
            !clean.contains('?') &&
            !clean.contains('！') &&
            !clean.contains('!')
        ) {
            return true
        }
        return false
    }

    private fun isCenteredSystemNoticeBox(
        box: VisibleTextBox,
        side: ChatBubbleSide = classifySide(box.bounds),
    ): Boolean {
        if (side != ChatBubbleSide.CENTER_SYSTEM) return false
        if (box.fromEditable || isBubbleStructureBox(box) || isNavigationControlBox(box)) return false
        val clsLower = box.cls.lowercase()
        if (clsLower.endsWith("button") || clsLower.endsWith("imagebutton") || clsLower.endsWith("edittext")) {
            return false
        }
        if (!box.isHighConfidenceText) return false
        return isStructuredSystemNoticeText(box.text)
    }

    private fun isNewMessagePillBox(box: VisibleTextBox): Boolean {
        val clean = box.text.trim()
        if (!NEW_MSG_PILL_REGEX.matches(clean)) return false
        if (isBubbleStructureBox(box)) return false
        if (box.bounds.size == 4 && box.bounds[0] >= 560 && box.bounds[2] >= 880) return true
        val side = classifySide(box.bounds)
        return side != ChatBubbleSide.LEFT_INBOUND && side != ChatBubbleSide.RIGHT_SELF
    }

    private fun isReturnToBottomPillBox(box: VisibleTextBox): Boolean {
        val clean = box.text.trim()
        if (!RETURN_TO_BOTTOM_PILL_REGEX.matches(clean)) return false
        if (isBubbleStructureBox(box)) return false
        if (box.bounds.size != 4) return false
        if (box.bounds[0] >= 560 && box.bounds[2] >= 880) return true
        return classifySide(box.bounds) == ChatBubbleSide.CENTER_SYSTEM && box.bounds[1] >= 650
    }

    internal fun hasNotAtBottomOcrEvidence(blocks: List<OcrLineBlock>): Boolean {
        if (blocks.isEmpty()) return false
        val measuredInputBarTopNorm = resolveMeasuredInputBarTopNorm(blocks)
        val ocrInputTopY = findOcrInputTopNormFromBlocks(blocks, measuredInputBarTopNorm)
        val maxBubbleY = computeCredibleMaxMessageBottomNorm(measuredInputBarTopNorm, ocrInputTopY)
        return blocks.any { blk ->
            if (blk.boundsNorm.size != 4) return@any false
            if (blk.boundsNorm[1] < 148 || blk.boundsNorm[3] > maxBubbleY) return@any false
            val box = VisibleTextBox(
                text = blk.text.trim(),
                cls = "OcrLine",
                bounds = blk.boundsNorm,
                confidence = blk.confidence,
                bubbleId = blk.bubbleId,
                bubbleBoundsNorm = blk.bubbleBoundsNorm,
                hasBubbleContainerProof = blk.hasBubbleContainerProof,
            )
            isNewMessagePillBox(box) || isReturnToBottomPillBox(box)
        }
    }

    internal fun hasNotAtBottomNodeEvidence(nodes: List<UiNodeSummary>): Boolean {
        if (nodes.isEmpty()) return false
        val inputTopY = nodes
            .filter { n ->
                n.bounds.size == 4 && n.bounds[1] >= 520 && (
                    n.flags.contains("editable") ||
                        isInputChromeAnchorBox(
                            VisibleTextBox(
                                text = n.text.trim(),
                                cls = n.cls,
                                bounds = n.bounds,
                                fromEditable = false,
                                res = n.res,
                                win = n.win,
                            )
                        )
                    )
            }
            .minOfOrNull { it.bounds[1] } ?: 870
        val maxBubbleY = minOf(870, inputTopY - 8)
        return nodes.any { n ->
            if (n.bounds.size != 4 || n.flags.contains("editable")) return@any false
            val isScrollableChatList = n.flags.contains("scrollable") &&
                n.bounds[3] > 300 &&
                (n.bounds[3] - n.bounds[1]) > 200
            if (isScrollableChatList && n.canScroll.contains("fwd")) {
                return@any true
            }
            if (n.bounds[1] < 148 || n.bounds[3] > maxBubbleY) return@any false
            val box = VisibleTextBox(
                text = n.text.trim(),
                cls = n.cls,
                bounds = n.bounds,
                fromEditable = false,
                res = n.res,
                win = n.win,
            )
            isNewMessagePillBox(box) || isReturnToBottomPillBox(box)
        }
    }

    internal fun hasAtBottomScrollableNodeProof(nodes: List<UiNodeSummary>): Boolean {
        if (nodes.isEmpty() || hasNotAtBottomNodeEvidence(nodes)) return false
        return nodes.any { n ->
            n.bounds.size == 4 &&
                n.flags.contains("scrollable") &&
                !n.flags.contains("editable") &&
                n.bounds[3] > 300 &&
                (n.bounds[3] - n.bounds[1]) > 200 &&
                n.canScroll.contains("back") &&
                !n.canScroll.contains("fwd")
        }
    }

    private fun isMergeableChatText(
        box: VisibleTextBox,
        maxBubbleY: Int = 870,
        measuredInputBarTopNorm: Int? = null,
    ): Boolean {
        val clean = box.text.trim()
        if (clean.isEmpty()) return false
        if (isNavigationChromeBox(box, maxBubbleY)) return false
        if (isNewMessagePillBox(box)) return false
        if (isInputChromeAnchorBox(box, measuredInputBarTopNorm)) return false
        val side = classifySide(box.bounds)
        if (side == ChatBubbleSide.CENTER_SYSTEM && !isBubbleStructureBox(box)) {
            if (TIME_BAR_REGEX.matches(clean)) return false
            if (isStructuredSystemNoticeText(clean)) return false
        }
        return true
    }

    private fun isMergeableChatLine(
        blk: OcrLineBlock,
        maxBubbleY: Int = 870,
        measuredInputBarTopNorm: Int? = null,
    ): Boolean {
        return isMergeableChatText(
            box = VisibleTextBox(
                text = resolveCorroboratedTimeBarText(blk) ?: blk.text.trim(),
                cls = "OcrLine",
                bounds = blk.boundsNorm,
                confidence = blk.confidence,
                bubbleId = blk.bubbleId,
                bubbleBoundsNorm = blk.bubbleBoundsNorm,
                hasBubbleContainerProof = blk.hasBubbleContainerProof,
            ),
            maxBubbleY = maxBubbleY,
            measuredInputBarTopNorm = measuredInputBarTopNorm,
        )
    }

    private fun hasMatchingBubbleContainer(prev: VisibleTextBox, blk: OcrLineBlock): Boolean {
        if (!prev.hasBubbleContainerProof || !blk.hasBubbleContainerProof) return false
        if (prev.bubbleId.isBlank() || prev.bubbleId != blk.bubbleId) return false
        val pb = prev.bubbleBoundsNorm
        val cb = blk.bubbleBoundsNorm
        if (pb != null || cb != null) {
            if (pb == null || cb == null || pb.size != 4 || cb.size != 4) return false
            if (abs(pb[0] - cb[0]) > 12 || abs(pb[1] - cb[1]) > 12 ||
                abs(pb[2] - cb[2]) > 12 || abs(pb[3] - cb[3]) > 12
            ) {
                return false
            }
            val lineB = blk.boundsNorm
            if (prev.bounds[0] < pb[0] - 8 || prev.bounds[2] > pb[2] + 8 ||
                lineB[0] < pb[0] - 8 || lineB[2] > pb[2] + 8 ||
                prev.bounds[1] < pb[1] - 8 || lineB[3] > pb[3] + 8
            ) {
                return false
            }
        }
        return true
    }

    private fun clusterOcrLineBoxes(
        blocks: List<OcrLineBlock>,
        conservativeManagerMode: Boolean = false,
        measuredInputBarTopNorm: Int? = resolveMeasuredInputBarTopNorm(blocks),
    ): OcrClusterResult {
        val sorted = blocks
            .filter {
                it.text.trim().isNotEmpty() &&
                    it.boundsNorm.size == 4 &&
                    it.boundsNorm[2] > it.boundsNorm[0] &&
                    it.boundsNorm[3] > it.boundsNorm[1]
            }
            .sortedWith(compareBy<OcrLineBlock> { it.boundsNorm[1] }.thenBy { it.boundsNorm[0] })

        val ocrInputTopY = findOcrInputTopNormFromBlocks(blocks, measuredInputBarTopNorm)
        val measuredMaxBubbleY = if (measuredInputBarTopNorm != null) {
            computeCredibleMaxMessageBottomNorm(measuredInputBarTopNorm, ocrInputTopY)
        } else {
            null
        }
        val effectiveChromeMaxBubbleY = measuredMaxBubbleY ?: 870

        fun isBoundsInMessageBand(bounds: IntArray): Boolean {
            if (measuredMaxBubbleY != null) {
                return bounds[1] >= 145 && bounds[3] <= measuredMaxBubbleY
            }
            val cy = (bounds[1] + bounds[3]) / 2
            return cy in 145..865
        }

        val clustered = mutableListOf<VisibleTextBox>()
        var uncertainInboundBoundary = false
        for (blk in sorted) {
            val txt = resolveCorroboratedTimeBarText(blk) ?: blk.text.trim()
            val anchorTxt = blk.anchorPrimaryText.trim().ifEmpty { txt }
            val b = blk.boundsNorm
            val inMessageBand = isBoundsInMessageBand(b)
            val side = classifyBoxOrContainerSide(b, blk.hasBubbleContainerProof, blk.bubbleBoundsNorm, blk.provenBubbleSide)
            val prev = clustered.lastOrNull()
            if (inMessageBand && prev != null && isBoundsInMessageBand(prev.bounds)) {
                val joinedTime = tryJoinSplitCenteredTimeBar(
                    aBounds = prev.bounds,
                    aText = prev.text,
                    aHasContainer = prev.hasBubbleContainerProof || prev.bubbleId.isNotBlank(),
                    bBounds = b,
                    bText = txt,
                    bHasContainer = hasBubbleContainerEvidence(blk),
                )
                if (joinedTime != null) {
                    clustered[clustered.lastIndex] = prev.copy(
                        text = joinedTime.first,
                        bounds = joinedTime.second,
                        confidence = combineConfidence(prev.confidence, blk.confidence),
                        isHighConfidenceText = prev.isHighConfidenceText && hasCorroboratedTextConfidence(blk),
                    )
                    continue
                }
            }
            if (inMessageBand && prev != null && (side == ChatBubbleSide.LEFT_INBOUND || side == ChatBubbleSide.RIGHT_SELF)) {
                val prevSide = classifyBoxOrContainerSide(prev.bounds, prev.hasBubbleContainerProof, prev.bubbleBoundsNorm, prev.provenBubbleSide)
                if (isBoundsInMessageBand(prev.bounds) &&
                    prevSide == side &&
                    isMergeableChatText(prev, effectiveChromeMaxBubbleY, measuredInputBarTopNorm) &&
                    isMergeableChatLine(blk, effectiveChromeMaxBubbleY, measuredInputBarTopNorm)
                ) {
                    val gapY = b[1] - prev.bounds[3]
                    val prevH = (prev.bounds[3] - prev.bounds[1]).coerceAtLeast(1)
                    val curH = (b[3] - b[1]).coerceAtLeast(1)
                    val minH = minOf(prevH, curH)
                    val maxContainerGap = maxOf(18, (minH * 0.75f).toInt()).coerceAtMost(32)
                    val leftDiff = abs(b[0] - prev.bounds[0])
                    val rightDiff = abs(b[2] - prev.bounds[2])
                    val containedInWidePrev = (prev.bounds[2] - prev.bounds[0]) >= 240 &&
                        b[0] >= prev.bounds[0] - 20 &&
                        b[2] <= prev.bounds[2] + 20
                    val alignedInsideBubble = leftDiff <= 45 || (side == ChatBubbleSide.RIGHT_SELF && rightDiff <= 45) || containedInWidePrev
                    val sameContainer = hasMatchingBubbleContainer(prev, blk)
                    val cardSpanWidth = prev.bubbleBoundsNorm?.takeIf { it.size == 4 }?.let { it[2] - it[0] } ?: 0
                    val provenCardMerge = sameContainer &&
                        cardSpanWidth >= 160 &&
                        b[1] >= prev.bounds[1] - 4 &&
                        gapY <= maxOf(maxContainerGap, 48)
                    if ((sameContainer && gapY in -8..maxContainerGap && alignedInsideBubble) || provenCardMerge) {
                        prev.bounds[0] = minOf(prev.bounds[0], b[0])
                        prev.bounds[1] = minOf(prev.bounds[1], b[1])
                        prev.bounds[2] = maxOf(prev.bounds[2], b[2])
                        prev.bounds[3] = maxOf(prev.bounds[3], b[3])
                        val hasAnySecondary = prev.secondaryText.isNotBlank() || blk.secondaryText.isNotBlank()
                        val mergedSecondary = if (hasAnySecondary) {
                            "${prev.secondaryText.ifBlank { prev.text }}\n${blk.secondaryText.ifBlank { txt }}"
                        } else {
                            ""
                        }
                        val prevEffSecConf = if (prev.secondaryText.isNotBlank()) prev.secondaryConfidence else prev.confidence
                        val curEffSecConf = if (blk.secondaryText.isNotBlank()) blk.secondaryConfidence else blk.confidence
                        clustered[clustered.lastIndex] = prev.copy(
                            text = "${prev.text}\n$txt",
                            anchorPrimaryText = "${prev.anchorPrimaryText}\n$anchorTxt",
                            confidence = combineConfidence(prev.confidence, blk.confidence),
                            isHighConfidenceText = prev.isHighConfidenceText && hasCorroboratedTextConfidence(blk),
                            secondaryText = mergedSecondary,
                            secondaryConfidence = if (mergedSecondary.isNotEmpty()) {
                                minOf(prevEffSecConf, curEffSecConf)
                            } else {
                                0f
                            },
                        )
                        continue
                    }
                    val explicitlySeparate = prev.hasBubbleContainerProof &&
                        blk.hasBubbleContainerProof &&
                        prev.bubbleId.isNotBlank() &&
                        blk.bubbleId.isNotBlank() &&
                        prev.bubbleId != blk.bubbleId
                    val ambiguousGapMax = if (conservativeManagerMode) {
                        maxOf(16, (minH * 0.45f).toInt()).coerceAtMost(26)
                    } else {
                        maxOf(14, (minH * 0.38f).toInt()).coerceAtMost(18)
                    }
                    if (!explicitlySeparate &&
                        side == ChatBubbleSide.LEFT_INBOUND &&
                        gapY in -8..ambiguousGapMax &&
                        leftDiff <= 45
                    ) {
                        uncertainInboundBoundary = true
                    }
                }
            }
            clustered.add(
                VisibleTextBox(
                    text = txt,
                    cls = "OcrLine",
                    bounds = b.copyOf(),
                    confidence = blk.confidence,
                    bubbleId = blk.bubbleId,
                    bubbleBoundsNorm = blk.bubbleBoundsNorm?.copyOf(),
                    hasBubbleContainerProof = blk.hasBubbleContainerProof,
                    isHighConfidenceText = hasCorroboratedTextConfidence(blk) ||
                        (conservativeManagerMode && VerifiedOperatorCommand.corroborated(blk)),
                    provenBubbleSide = blk.provenBubbleSide,
                    secondaryText = blk.secondaryText,
                    secondaryConfidence = blk.secondaryConfidence,
                    anchorPrimaryText = anchorTxt,
                )
            )
        }
        return OcrClusterResult(
            boxes = clustered,
            hasUncertainInboundBoundary = uncertainInboundBoundary,
        )
    }

    private fun classifyProvenContainerSide(containerBounds: IntArray): ChatBubbleSide {
        val x1 = containerBounds[0].coerceIn(0, 1000)
        val x2 = containerBounds[2].coerceIn(0, 1000)
        val ml = x1
        val mr = 1000 - x2
        if (ml <= 235 && mr >= ml + 45 && x2 <= 855) return ChatBubbleSide.LEFT_INBOUND
        if (mr <= 235 && ml >= mr + 45 && x1 >= 145) return ChatBubbleSide.RIGHT_SELF
        if (x2 - x1 >= 600) {
            if (ml <= 190 && mr >= 145 && mr >= ml + 24 && x2 <= 855) return ChatBubbleSide.LEFT_INBOUND
            if (mr <= 190 && ml >= 145 && ml >= mr + 24 && x1 >= 145) return ChatBubbleSide.RIGHT_SELF
        }
        return classifySide(containerBounds)
    }

    internal fun classifyBoxOrContainerSide(
        bounds: IntArray,
        hasBubbleContainerProof: Boolean,
        bubbleBoundsNorm: IntArray?,
        provenBubbleSide: Int = 0,
    ): ChatBubbleSide {
        if (hasBubbleContainerProof && bubbleBoundsNorm != null && bubbleBoundsNorm.size == 4 && bounds.size == 4) {
            if (bounds[0] >= bubbleBoundsNorm[0] - 8 && bounds[2] <= bubbleBoundsNorm[2] + 8) {
                if (provenBubbleSide == 1) return ChatBubbleSide.LEFT_INBOUND
                if (provenBubbleSide == 2) return ChatBubbleSide.RIGHT_SELF
                val containerSide = classifyProvenContainerSide(bubbleBoundsNorm)
                if (containerSide == ChatBubbleSide.LEFT_INBOUND || containerSide == ChatBubbleSide.RIGHT_SELF) {
                    return containerSide
                }
            }
        }
        val raw = classifySide(bounds)
        if (raw == ChatBubbleSide.LEFT_INBOUND || raw == ChatBubbleSide.RIGHT_SELF) return raw
        return raw
    }

    /**
     * Join soft-wrapped OCR lines of a single bubble: CJK wraps must not gain a space in the
     * middle of a word (e.g. "怎么一直收\n不到你的消息" -> "怎么一直收不到你的消息"), whereas
     * two adjacent ASCII words keep a single separating space.
     */
    internal fun normalizeWrappedBubbleLines(raw: String): String {
        if ('\n' !in raw) return raw.replace(Regex("\\s+"), " ").trim()
        val parts = raw.split('\n').map { it.replace(Regex("\\s+"), " ").trim() }.filter { it.isNotEmpty() }
        return joinWrappedParts(parts)
    }

    private fun classifySide(bounds: IntArray): ChatBubbleSide {
        val x1 = bounds[0].coerceIn(0, 1000)
        val x2 = bounds[2].coerceIn(0, 1000)
        val cx = (x1 + x2) / 2
        val marginLeft = x1
        val marginRight = 1000 - x2

        // Centered banners / timestamps
        if (abs(marginLeft - marginRight) <= 45 && cx in 310..690) {
            return ChatBubbleSide.CENTER_SYSTEM
        }
        // Clear left-aligned inbound bubble (customer avatar on left ~25..135, text starts ~135..220)
        if (marginLeft <= 235 && marginRight >= marginLeft + 45 && x2 <= 855) {
            return ChatBubbleSide.LEFT_INBOUND
        }
        // Clear right-aligned outbound bubble (self avatar on right ~865..975, bubble ends ~765..865)
        if (marginRight <= 235 && marginLeft >= marginRight + 45 && x1 >= 145) {
            return ChatBubbleSide.RIGHT_SELF
        }
        return ChatBubbleSide.AMBIGUOUS
    }

    private val TOP_LEFT_BACK_UNREAD_BADGE_REGEX = Regex("""^[<＜«‹\[(（]?\s*\d{1,4}\+?\s*[\])）]?$""")

    internal fun isTopLeftBackUnreadBadge(text: String, cxNorm: Int): Boolean =
        cxNorm < 225 && TOP_LEFT_BACK_UNREAD_BADGE_REGEX.matches(text.trim())

    private fun parseVisiblePrivateChat(
        boxes: List<VisibleTextBox>,
        requiredTargetName: String?,
        hasUncertainInboundBoundary: Boolean = false,
        rawNodes: List<UiNodeSummary> = emptyList(),
        measuredInputBarTopNorm: Int? = null,
    ): ParsedPrivateChatScreen {
        val rawHeaderCandidates = boxes
            .filter { box ->
                val cy = (box.bounds[1] + box.bounds[3]) / 2
                val cx = (box.bounds[0] + box.bounds[2]) / 2
                cy in 25..148 && cx in 100..875 &&
                    !isTopLeftBackUnreadBadge(box.text, cx) &&
                    box.text !in NON_HEADER_LABELS &&
                    !TIME_BAR_REGEX.matches(box.text) &&
                    !STATUS_BAR_REGEX.matches(box.text)
            }
        val minActionBarCy = rawHeaderCandidates
            .minOfOrNull { (it.bounds[1] + it.bounds[3]) / 2 }
            ?: 25
        // Prevent scrolled-up chat bubble lines near the top divider (cy ~ 115..148 on 20:9 screens,
        // e.g. ASCII "github.com/" with higher ML Kit score than 2-char CJK title "酷客" at cy ~ 74)
        // from entering headerCandidates alongside the real ActionBar title!
        val headerCandidates = rawHeaderCandidates
            .filter { ((it.bounds[1] + it.bounds[3]) / 2) <= minActionBarCy + 24 }
            .sortedWith(
                compareBy<VisibleTextBox> { abs(((it.bounds[0] + it.bounds[2]) / 2) - 500) / 160 }
                    .thenBy { it.bounds[1] }
            )

        if (headerCandidates.isEmpty()) {
            return ParsedPrivateChatScreen(
                ok = false,
                errorCode = "CHAT_HEADER_MISSING",
                errorReasonZh = "未读取到聊天窗口顶部对方标题，无法确认当前单聊对象",
            )
        }

        for (h in headerCandidates) {
            if (isGroupHeaderTitle(h.text) || GROUP_HEADER_SUBTITLE_REGEX.matches(h.text.trim())) {
                return ParsedPrivateChatScreen(
                    ok = false,
                    errorCode = "GROUP_CHAT_FORBIDDEN",
                    errorReasonZh = "检测到当前为微信群聊，仅支持单个私聊窗口",
                    observedHeaderTitle = h.text,
                    isGroupDetected = true,
                )
            }
        }
        detectGroupHeaderFromBoxes(headerCandidates)?.let { groupTitle ->
            return ParsedPrivateChatScreen(
                ok = false,
                errorCode = "GROUP_CHAT_FORBIDDEN",
                errorReasonZh = "检测到当前为微信群聊，仅支持单个私聊窗口",
                observedHeaderTitle = groupTitle,
                isGroupDetected = true,
            )
        }

        val reliableHeaders = headerCandidates.filter { it.isHighConfidenceText }
        val primaryHeader: String
        if (requiredTargetName != null) {
            val normTarget = normalizeTitle(requiredTargetName)
            val isPermanentlyVerifiedTarget =
                WeChatIsolationController.engine.findUniquePermanentContactByDisplayTitle(requiredTargetName) != null
            val matchedHeader = reliableHeaders.firstOrNull { normalizeTitle(it.text) == normTarget }
                ?: if (isPermanentlyVerifiedTarget) {
                    headerCandidates.firstOrNull {
                        it.confidence >= 0.28f && normalizeTitle(it.text) == normTarget
                    }
                } else {
                    null
                }
            if (matchedHeader == null) {
                val uncertainTargetOrHeader = reliableHeaders.isEmpty() ||
                    headerCandidates.any { !it.isHighConfidenceText && normalizeTitle(it.text) == normTarget }
                if (uncertainTargetOrHeader) {
                    return ParsedPrivateChatScreen(
                        ok = false,
                        errorCode = "OCR_LOW_CONFIDENCE",
                        errorReasonZh = "当前单聊顶部标题识字置信度不足，已保守中止，请保持画面清晰后重试",
                    )
                }
                val observedHeader = reliableHeaders.first().text
                return ParsedPrivateChatScreen(
                    ok = false,
                    errorCode = "CHAT_TITLE_MISMATCH",
                    errorReasonZh = "当前单聊顶部标题「$observedHeader」与指定对象「$requiredTargetName」不一致，已阻断采集",
                    observedHeaderTitle = observedHeader,
                )
            }
            primaryHeader = matchedHeader.text
        } else {
            if (reliableHeaders.isEmpty()) {
                return ParsedPrivateChatScreen(
                    ok = false,
                    errorCode = "OCR_LOW_CONFIDENCE",
                    errorReasonZh = "当前单聊顶部标题识字置信度不足，无法确认私聊对象，请保持画面清晰后重试",
                )
            }
            primaryHeader = reliableHeaders.first().text.trim()
        }

        val bottomTabCount = boxes.count { b ->
            b.bounds[1] >= 860 && b.text in setOf("微信", "通讯录", "发现", "我")
        }
        if (bottomTabCount >= 2) {
            return ParsedPrivateChatScreen(
                ok = false,
                errorCode = "NOT_IN_PRIVATE_CHAT",
                errorReasonZh = "当前位于微信主页而非私聊页，请进入目标私聊窗口",
                observedHeaderTitle = primaryHeader,
            )
        }

        val ocrInputTopY = boxes
            .filter { b -> isInputChromeAnchorBox(b, measuredInputBarTopNorm) }
            .minOfOrNull { it.bounds[1] }
        val maxBubbleY = computeCredibleMaxMessageBottomNorm(measuredInputBarTopNorm, ocrInputTopY)

        val messageCandidates = boxes
            .filter { b ->
                b.bounds[1] >= 148 && b.bounds[3] <= maxBubbleY &&
                    !isNavigationChromeBox(b, maxBubbleY) &&
                    !isNewMessagePillBox(b) &&
                    !b.fromEditable
            }
            .sortedWith(compareBy<VisibleTextBox> { it.bounds[1] }.thenBy { it.bounds[0] })

        if (detectGroupUiStructureInBoxes(messageCandidates, maxBubbleY) ||
            hasGroupA11yNodeStructure(rawNodes, maxBubbleY)
        ) {
            return ParsedPrivateChatScreen(
                ok = false,
                errorCode = "GROUP_CHAT_FORBIDDEN",
                errorReasonZh = "聊天界面结构发现群聊特征，已中止单聊采集",
                observedHeaderTitle = primaryHeader,
                isGroupDetected = true,
            )
        }

        val parsedItems = mutableListOf<ParsedChatItem>()
        var currentSectionTime = ""
        var hasLowConfidenceInbound = false
        var hasUncertainNoticeOrBubble = false
        var uncertainNoticeDetail = PrivateChatUncertainDetail.NONE

        for (box in messageCandidates) {
            val txt = box.text.trim()
            if (txt.isEmpty()) continue

            val rawSide = classifySide(box.bounds)
            if (rawSide == ChatBubbleSide.CENTER_SYSTEM && !isBubbleStructureBox(box) && TIME_BAR_REGEX.matches(txt)) {
                if (!box.isHighConfidenceText) {
                    hasUncertainNoticeOrBubble = true
                    if (uncertainNoticeDetail == PrivateChatUncertainDetail.NONE) {
                        uncertainNoticeDetail = PrivateChatUncertainDetail.LOW_CONF_TIME_BAR
                    }
                    logLowConfidenceParseItemIfDebug("TIME_BAR", box, txt)
                    parsedItems.add(
                        ParsedChatItem(
                            text = txt,
                            side = ChatBubbleSide.AMBIGUOUS,
                            msgType = "ambiguous",
                            sectionTimeHint = currentSectionTime,
                            bounds = box.bounds.copyOf(),
                            confidence = box.confidence,
                            hasBubbleContainerProof = box.hasBubbleContainerProof,
                            hasCorroboratedConfidence = false,
                        )
                    )
                    continue
                }
                currentSectionTime = txt
                parsedItems.add(
                    ParsedChatItem(
                        text = txt,
                        side = ChatBubbleSide.CENTER_SYSTEM,
                        msgType = "system",
                        sectionTimeHint = currentSectionTime,
                        bounds = box.bounds.copyOf(),
                        isSystemNotice = false,
                        confidence = box.confidence,
                        hasCorroboratedConfidence = true,
                        canonicalAnchorText = canonicalizeMergedBubbleTextForAnchor(txt),
                    )
                )
                continue
            }

            if (isCenteredSystemNoticeBox(box, rawSide)) {
                parsedItems.add(
                    ParsedChatItem(
                        text = txt,
                        side = ChatBubbleSide.CENTER_SYSTEM,
                        msgType = "system",
                        sectionTimeHint = currentSectionTime,
                        bounds = box.bounds.copyOf(),
                        isSystemNotice = true,
                        confidence = box.confidence,
                        hasCorroboratedConfidence = true,
                    )
                )
                continue
            }

            val side = classifyBoxOrContainerSide(box.bounds, box.hasBubbleContainerProof, box.bubbleBoundsNorm, box.provenBubbleSide)

            if (side == ChatBubbleSide.RIGHT_SELF) {
                val normText = normalizeWrappedBubbleLines(txt)
                if (normText.isNotEmpty()) {
                    val canonText = canonicalizeMergedBubbleTextForAnchor(box.anchorPrimaryText.ifEmpty { txt })
                    if (!box.isHighConfidenceText) {
                        hasUncertainNoticeOrBubble = true
                        if (uncertainNoticeDetail == PrivateChatUncertainDetail.NONE) {
                            uncertainNoticeDetail = PrivateChatUncertainDetail.RIGHT_SELF_LOW_CONF
                        }
                        logLowConfidenceParseItemIfDebug("RIGHT_SELF", box, txt)
                    }
                    parsedItems.add(
                        ParsedChatItem(
                            text = normText,
                            side = ChatBubbleSide.RIGHT_SELF,
                            msgType = if (normText in NON_TEXT_PLACEHOLDERS) "non_text" else "text",
                            sectionTimeHint = currentSectionTime,
                            bounds = box.bounds.copyOf(),
                            confidence = box.confidence,
                            hasBubbleContainerProof = box.hasBubbleContainerProof,
                            hasCorroboratedConfidence = box.isHighConfidenceText,
                            canonicalAnchorText = canonText,
                        )
                    )
                }
                continue
            }

            if (side != ChatBubbleSide.LEFT_INBOUND) {
                val normText = txt.replace(Regex("\\s+"), " ").trim()
                val hasSystemKeyword = SYSTEM_NOTICE_PREFIXES.any { normText.contains(it) }
                if (!box.isHighConfidenceText || isBubbleStructureBox(box) || hasSystemKeyword) {
                    hasUncertainNoticeOrBubble = true
                    if (uncertainNoticeDetail == PrivateChatUncertainDetail.NONE) {
                        uncertainNoticeDetail = if (side == ChatBubbleSide.CENTER_SYSTEM) {
                            PrivateChatUncertainDetail.CENTERED_NOTICE_UNCERTAIN
                        } else {
                            PrivateChatUncertainDetail.BUBBLE_SIDE_AMBIGUOUS
                        }
                    }
                        logLowConfidenceParseItemIfDebug("AMBIGUOUS_${side}", box, txt)
                }
                parsedItems.add(
                    ParsedChatItem(
                        text = normText,
                        side = ChatBubbleSide.AMBIGUOUS,
                        msgType = "ambiguous",
                        sectionTimeHint = currentSectionTime,
                        bounds = box.bounds.copyOf(),
                        confidence = box.confidence,
                        hasBubbleContainerProof = box.hasBubbleContainerProof,
                        hasCorroboratedConfidence = false,
                        canonicalAnchorText = canonicalizeMergedBubbleTextForAnchor(txt),
                    )
                )
                continue
            }

            val normText = normalizeWrappedBubbleLines(txt)
            if (normText.isEmpty()) continue
            val canonText = canonicalizeMergedBubbleTextForAnchor(box.anchorPrimaryText.ifEmpty { txt })
            if (!box.isHighConfidenceText) {
                hasLowConfidenceInbound = true
                logLowConfidenceParseItemIfDebug("LEFT_INBOUND", box, txt)
            }
            val msgType = if (normText in NON_TEXT_PLACEHOLDERS) "non_text" else "text"
            parsedItems.add(
                ParsedChatItem(
                    text = normText,
                    side = ChatBubbleSide.LEFT_INBOUND,
                    msgType = msgType,
                    sectionTimeHint = currentSectionTime,
                    bounds = box.bounds.copyOf(),
                    confidence = box.confidence,
                    hasBubbleContainerProof = box.hasBubbleContainerProof,
                    hasCorroboratedConfidence = box.isHighConfidenceText,
                    canonicalAnchorText = canonText,
                )
            )
        }

        val resolvedUncertainDetail = when {
            hasLowConfidenceInbound -> PrivateChatUncertainDetail.LEFT_INBOUND_LOW_CONF
            hasUncertainNoticeOrBubble -> uncertainNoticeDetail.takeIf { it != PrivateChatUncertainDetail.NONE }
                ?: PrivateChatUncertainDetail.OTHER
            hasUncertainInboundBoundary -> PrivateChatUncertainDetail.MANAGER_BOUNDARY_UNCERTAIN
            else -> PrivateChatUncertainDetail.NONE
        }
        return ParsedPrivateChatScreen(
            ok = true,
            observedHeaderTitle = primaryHeader,
            isGroupDetected = false,
            items = parsedItems,
            hasUncertainInboundBoundary = hasUncertainInboundBoundary,
            hasLowConfidenceInbound = hasLowConfidenceInbound,
            hasUncertainNoticeOrBubble = hasUncertainNoticeOrBubble,
            uncertainDetail = resolvedUncertainDetail,
        )
    }

    private fun logLowConfidenceParseItemIfDebug(tag: String, box: VisibleTextBox, txt: String) {
        if (!com.touchlink.android.BuildConfig.DEBUG) return
        runCatching {
            val b = box.bounds.joinToString(",")
            android.util.Log.i(
                "TouchLink",
                "[LIVE_OCR_LINE] kind=$tag b=[$b] pConf=%.3f isHigh=%s textLen=%d secConf=%.3f".format(
                    box.confidence, box.isHighConfidenceText, txt.length, box.secondaryConfidence,
                ),
            )
        }
    }

    private fun sha256HexForDiag(raw: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    private fun resolveVerifiedStableContactId(
        verifiedContact: VerifiedContactSession?,
        verifiedWechatId: String,
        observedHeaderTitle: String,
    ): String {
        if (verifiedContact == null) return ""
        if (verifiedContact.cloneSlot != WeChatSlot.PRIMARY.wire) return ""
        if (verifiedContact.primaryWechatId != verifiedWechatId) return ""
        val stableId = verifiedContact.stableContactId.trim()
        if (stableId.isEmpty()) return ""
        val titleMatches = WeChatInAppAccountDetector.titlesMatch(verifiedContact.displayTitle, observedHeaderTitle) ||
            WeChatInAppAccountDetector.titlesMatch(verifiedContact.chatWindowTitle, observedHeaderTitle) ||
            (verifiedContact.profileNickname.isNotBlank() &&
                WeChatInAppAccountDetector.titlesMatch(verifiedContact.profileNickname, observedHeaderTitle))
        return if (titleMatches) stableId else ""
    }

    private fun itemsOverlapCompatible(a: BackfillContextItem, b: ParsedChatItem): Boolean {
        if (a.side != b.side) return false
        val aCanon = a.canonicalText.ifEmpty { canonicalizeMergedBubbleTextForAnchor(a.text) }
        val bCanon = b.resolvedAnchorText()
        if (aCanon != bCanon) return false
        val aTime = canonicalizeSectionTimeHintForAnchor(a.sectionTimeHint)
        val bTime = canonicalizeSectionTimeHintForAnchor(b.sectionTimeHint)
        return aTime.isEmpty() || bTime.isEmpty() || aTime == bTime
    }

    private data class OverlapResolution(
        val matchedByIndex: Array<BackfillContextItem?>,
        val matchedCount: Int,
        val ambiguousBoundary: Boolean,
    )

    private fun resolveBackfillOverlap(
        currSeq: List<ParsedChatItem>,
        priors: List<List<BackfillContextItem>>,
    ): OverlapResolution {
        val m = currSeq.size
        val matched = arrayOfNulls<BackfillContextItem>(m)
        if (m == 0 || priors.isEmpty()) {
            return OverlapResolution(matched, 0, false)
        }
        var ambiguousBoundary = false
        for (prevSeq in priors.asReversed()) {
            val n = prevSeq.size
            if (n == 0) continue

            if (m == n && (0 until m).all { j -> itemsOverlapCompatible(prevSeq[j], currSeq[j]) }) {
                for (j in 0 until m) {
                    if (matched[j] == null) matched[j] = prevSeq[j]
                }
                continue
            }

            if (m < n) {
                val sliceHits = mutableListOf<Int>()
                for (s in 0..(n - m)) {
                    if ((0 until m).all { j -> itemsOverlapCompatible(prevSeq[s + j], currSeq[j]) }) {
                        sliceHits.add(s)
                    }
                }
                if (sliceHits.isNotEmpty()) {
                    if (m >= 2 && sliceHits.size == 1) {
                        val s = sliceHits[0]
                        for (j in 0 until m) {
                            if (matched[j] == null) matched[j] = prevSeq[s + j]
                        }
                        continue
                    } else if (m == 1) {
                        ambiguousBoundary = true
                        continue
                    } else if (sliceHits.size > 1) {
                        val firstSlice = sliceHits[0]
                        val allIdenticalCaptured = sliceHits.all { s ->
                            (0 until m).all { j ->
                                prevSeq[s + j].dedupeKey.isEmpty() || prevSeq[s + j].dedupeKey == prevSeq[firstSlice + j].dedupeKey
                            }
                        }
                        if (allIdenticalCaptured) {
                            for (j in 0 until m) {
                                if (matched[j] == null) matched[j] = prevSeq[firstSlice + j]
                            }
                            continue
                        }
                        ambiguousBoundary = true
                        continue
                    }
                }
            }

            if (n < m) {
                val supHits = mutableListOf<Int>()
                for (c in 0..(m - n)) {
                    if ((0 until n).all { i -> itemsOverlapCompatible(prevSeq[i], currSeq[c + i]) }) {
                        supHits.add(c)
                    }
                }
                if (supHits.isNotEmpty()) {
                    if (n >= 2 && supHits.size == 1) {
                        val c = supHits[0]
                        for (i in 0 until n) {
                            if (matched[c + i] == null) matched[c + i] = prevSeq[i]
                        }
                        continue
                    } else {
                        ambiguousBoundary = true
                        continue
                    }
                }
            }

            var matchedBoundary = false
            val maxK = minOf(n, m)
            for (k in maxK downTo 1) {
                val downOk = (0 until k).all { off -> itemsOverlapCompatible(prevSeq[n - k + off], currSeq[off]) }
                if (downOk) {
                    if (k >= 2) {
                        for (off in 0 until k) {
                            if (matched[off] == null) matched[off] = prevSeq[n - k + off]
                        }
                        matchedBoundary = true
                    } else {
                        ambiguousBoundary = true
                    }
                    break
                }
            }
            if (!matchedBoundary) {
                for (k in maxK downTo 1) {
                    val upOk = (0 until k).all { off -> itemsOverlapCompatible(prevSeq[off], currSeq[m - k + off]) }
                    if (upOk) {
                        if (k >= 2) {
                            for (off in 0 until k) {
                                if (matched[m - k + off] == null) matched[m - k + off] = prevSeq[off]
                            }
                        } else {
                            ambiguousBoundary = true
                        }
                        break
                    }
                }
            }
        }
        val count = matched.count { it != null }
        return OverlapResolution(matched, count, ambiguousBoundary && count == 0)
    }

    private fun buildContextSignature(currSeq: List<ParsedChatItem>, index: Int): String {
        val item = currSeq[index]
        val prevParts = ArrayList<String>(3)
        val startIdx = (index - 3).coerceAtLeast(0)
        for (p in startIdx until index) {
            prevParts.add("${currSeq[p].side.name}:${currSeq[p].resolvedAnchorText()}")
        }
        val prevSig = if (prevParts.isEmpty()) "START" else prevParts.joinToString(">")
        val nextSig = if (prevParts.isEmpty()) {
            val endIdx = (index + 2).coerceAtMost(currSeq.lastIndex)
            if (index + 1 <= endIdx) {
                (index + 1..endIdx).joinToString(">") { n -> "${currSeq[n].side.name}:${currSeq[n].resolvedAnchorText()}" }
            } else {
                "END"
            }
        } else {
            ""
        }
        val canonTime = canonicalizeSectionTimeHintForAnchor(item.sectionTimeHint)
        return "$canonTime|$prevSig|$nextSig|${item.resolvedAnchorText()}"
    }

    private fun extractVerifiedInbound(
        boxes: List<VisibleTextBox>,
        targetCustomerName: String,
        verifiedWechatId: String,
        sourceMode: String,
        alreadyCapturedKeys: Set<String>,
        hasUncertainInboundBoundary: Boolean = false,
        conservativeManagerMode: Boolean = false,
        rawNodes: List<UiNodeSummary> = emptyList(),
        verifiedContact: VerifiedContactSession? = null,
        priorViewportsByScope: Map<String, List<List<BackfillContextItem>>> = emptyMap(),
        maxWireFrameBytes: Int = WECHAT_MAX_EVENT_FRAME_BYTES,
        bindingSnapshot: WeChatBindingSnapshot = WeChatBindingSnapshot(),
        measuredInputBarTopNorm: Int? = null,
    ): ChatBackfillExtractResult {
        val parsed = parseVisiblePrivateChat(
            boxes = boxes,
            requiredTargetName = targetCustomerName,
            hasUncertainInboundBoundary = hasUncertainInboundBoundary,
            rawNodes = rawNodes,
            measuredInputBarTopNorm = measuredInputBarTopNorm,
        )
        if (!parsed.ok) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = parsed.errorCode,
                errorReasonZh = parsed.errorReasonZh,
                targetCustomerName = targetCustomerName,
                observedHeaderTitle = parsed.observedHeaderTitle,
                sourceMode = sourceMode,
                verifiedWechatId = verifiedWechatId,
                isGroupDetected = parsed.isGroupDetected,
            )
        }
        if (parsed.hasUncertainNoticeOrBubble) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                errorReasonZh = "检测到消息气泡与系统通知归属或识字置信度不清，已保守中止提取，请确认画面清晰后重试",
                targetCustomerName = targetCustomerName,
                observedHeaderTitle = parsed.observedHeaderTitle,
                sourceMode = sourceMode,
                verifiedWechatId = verifiedWechatId,
            )
        }
        if ((conservativeManagerMode || sourceMode == "real_device_ocr") && parsed.hasLowConfidenceInbound) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "OCR_LOW_CONFIDENCE",
                errorReasonZh = "识字置信度不足，已保守中止提取，请确认画面清晰后重试",
                targetCustomerName = targetCustomerName,
                observedHeaderTitle = parsed.observedHeaderTitle,
                sourceMode = sourceMode,
                verifiedWechatId = verifiedWechatId,
            )
        }

        val scopedContact = verifiedContact?.takeIf { it.matchesBindingSnapshot(bindingSnapshot) }
        val resolvedStableContactId = resolveVerifiedStableContactId(
            verifiedContact = scopedContact,
            verifiedWechatId = verifiedWechatId,
            observedHeaderTitle = parsed.observedHeaderTitle,
        )
        val contactHash = if (resolvedStableContactId.isNotEmpty()) {
            sha256Hex(resolvedStableContactId).take(12)
        } else {
            ""
        }

        val targetHash = sha256Hex(targetCustomerName).take(12)
        val accountHash = sha256Hex(verifiedWechatId).take(12)
        val bindingPrefix = if (bindingSnapshot.cleanSubscriptionId.isNotEmpty() && bindingSnapshot.validBindingVersion != null) {
            "sub:${bindingSnapshot.cleanSubscriptionId}:bv:${bindingSnapshot.validBindingVersion}:"
        } else {
            ""
        }
        val scopeKey = if (contactHash.isNotEmpty()) {
            "${bindingPrefix}primary:$accountHash:cid:$contactHash"
        } else {
            "${bindingPrefix}primary:$accountHash:$targetHash"
        }
        val priors = priorViewportsByScope[scopeKey].orEmpty()

        val seqItems = ArrayList<ParsedChatItem>(parsed.items.size)
        var skippedSelf = 0
        var skippedSystem = 0
        for (item in parsed.items) {
            when {
                item.isSystemNotice || item.side == ChatBubbleSide.CENTER_SYSTEM || item.side == ChatBubbleSide.AMBIGUOUS -> {
                    skippedSystem++
                    if (!item.isSystemNotice && item.side == ChatBubbleSide.CENTER_SYSTEM) {
                        seqItems.add(item)
                    }
                }
                item.side == ChatBubbleSide.RIGHT_SELF -> {
                    skippedSelf++
                    seqItems.add(item)
                }
                item.side == ChatBubbleSide.LEFT_INBOUND -> {
                    seqItems.add(item)
                }
            }
        }

        val overlap = resolveBackfillOverlap(seqItems, priors)
        if (overlap.ambiguousBoundary) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "BACKFILL_OVERLAP_AMBIGUOUS",
                errorReasonZh = "跨视口边界仅存在单条孤立或同文重叠，无法确认是否已补收，请微调滚动使至少2条相邻消息重叠后重试",
                targetCustomerName = targetCustomerName,
                observedHeaderTitle = parsed.observedHeaderTitle,
                sourceMode = sourceMode,
                verifiedWechatId = verifiedWechatId,
                skippedSelfCount = skippedSelf,
                skippedSystemCount = skippedSystem,
                verifiedStableContactId = resolvedStableContactId,
                scopeKey = scopeKey,
            )
        }

        val inbound = mutableListOf<ChatBackfillMessage>()
        val viewportContextItems = ArrayList<BackfillContextItem>(seqItems.size)
        val perContextOccurrences = HashMap<String, Int>()
        val disjointViewportTag = if (priors.isNotEmpty() && overlap.matchedCount == 0) {
            "vp_${priors.size}"
        } else {
            ""
        }

        for ((idx, item) in seqItems.withIndex()) {
            if (item.side != ChatBubbleSide.LEFT_INBOUND) {
                viewportContextItems.add(
                    BackfillContextItem(
                        side = item.side,
                        text = item.text,
                        sectionTimeHint = item.sectionTimeHint,
                        canonicalText = item.resolvedAnchorText(),
                    )
                )
                continue
            }

            val matchedPrior = overlap.matchedByIndex[idx]
            val resolvedSourceMsgId: String
            val resolvedDedupeKey: String
            if (matchedPrior != null && matchedPrior.sourceMsgId.isNotBlank() && matchedPrior.dedupeKey.isNotBlank()) {
                resolvedSourceMsgId = matchedPrior.sourceMsgId
                resolvedDedupeKey = matchedPrior.dedupeKey
            } else {
                val ctxSig = buildContextSignature(seqItems, idx)
                val occIdx = perContextOccurrences.getOrDefault(ctxSig, 0)
                perContextOccurrences[ctxSig] = occIdx + 1

                val baseHash = sha256Hex(ctxSig).take(16)
                val baseId = if (contactHash.isNotEmpty()) {
                    "bkf_${accountHash}_cid_${contactHash}_${baseHash}_$occIdx"
                } else {
                    "bkf_${accountHash}_${targetHash}_${baseHash}_$occIdx"
                }
                val baseKey = if (contactHash.isNotEmpty()) {
                    "bkf:primary:$accountHash:cid:$contactHash:$baseHash:$occIdx"
                } else {
                    "bkf:primary:$accountHash:$targetHash:$baseHash:$occIdx"
                }
                if (disjointViewportTag.isNotEmpty() && baseKey in alreadyCapturedKeys) {
                    val disambigHash = sha256Hex("$ctxSig|$disjointViewportTag").take(16)
                    resolvedSourceMsgId = if (contactHash.isNotEmpty()) {
                        "bkf_${accountHash}_cid_${contactHash}_${disambigHash}_$occIdx"
                    } else {
                        "bkf_${accountHash}_${targetHash}_${disambigHash}_$occIdx"
                    }
                    resolvedDedupeKey = if (contactHash.isNotEmpty()) {
                        "bkf:primary:$accountHash:cid:$contactHash:$disambigHash:$occIdx"
                    } else {
                        "bkf:primary:$accountHash:$targetHash:$disambigHash:$occIdx"
                    }
                } else {
                    resolvedSourceMsgId = baseId
                    resolvedDedupeKey = baseKey
                }
            }

            viewportContextItems.add(
                BackfillContextItem(
                    side = item.side,
                    text = item.text,
                    sectionTimeHint = item.sectionTimeHint,
                    sourceMsgId = resolvedSourceMsgId,
                    dedupeKey = resolvedDedupeKey,
                    canonicalText = item.resolvedAnchorText(),
                )
            )
            if (matchedPrior != null || resolvedDedupeKey in alreadyCapturedKeys) {
                continue
            }

            inbound.add(
                ChatBackfillMessage(
                    text = item.text,
                    direction = "inbound",
                    msgType = item.msgType,
                    sourceMsgId = resolvedSourceMsgId,
                    dedupeKey = resolvedDedupeKey,
                    sectionTimeHint = item.sectionTimeHint,
                    bounds = item.bounds.copyOf(),
                )
            )
        }

        if (inbound.isEmpty()) {
            val detail = if (skippedSelf > 0) {
                "当前可见画面仅包含自己发出的消息（已排除 $skippedSelf 条己方气泡）或无新增客户来信"
            } else {
                "当前可见单聊窗口中未读取到新的客户来信气泡"
            }
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "NO_INBOUND_MESSAGES",
                errorReasonZh = detail,
                targetCustomerName = targetCustomerName,
                observedHeaderTitle = parsed.observedHeaderTitle,
                sourceMode = sourceMode,
                verifiedWechatId = verifiedWechatId,
                skippedSelfCount = skippedSelf,
                skippedSystemCount = skippedSystem,
                verifiedStableContactId = resolvedStableContactId,
                scopeKey = scopeKey,
                viewportItems = viewportContextItems,
            )
        }

        val result = ChatBackfillExtractResult(
            ok = true,
            targetCustomerName = targetCustomerName,
            observedHeaderTitle = parsed.observedHeaderTitle,
            sourceMode = sourceMode,
            verifiedWechatId = verifiedWechatId,
            inboundMessages = inbound,
            skippedSelfCount = skippedSelf,
            skippedSystemCount = skippedSystem,
            isGroupDetected = false,
            verifiedStableContactId = resolvedStableContactId,
            scopeKey = scopeKey,
            viewportItems = viewportContextItems,
            subscriptionId = bindingSnapshot.cleanSubscriptionId,
            bindingVersion = bindingSnapshot.validBindingVersion,
            managedProfileActive = bindingSnapshot.managedProfileActive,
        )
        val wireErr = validateWeChatWireLimits(
            eventType = "WECHAT_CHAT_BACKFILL",
            payload = result.toWirePayload(verifiedContact = scopedContact),
            maxFrameBytes = maxWireFrameBytes,
        )
        if (wireErr != null) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = wireErr.first,
                errorReasonZh = wireErr.second,
                targetCustomerName = targetCustomerName,
                observedHeaderTitle = parsed.observedHeaderTitle,
                sourceMode = sourceMode,
                verifiedWechatId = verifiedWechatId,
                skippedSelfCount = skippedSelf,
                skippedSystemCount = skippedSystem,
                verifiedStableContactId = resolvedStableContactId,
                scopeKey = scopeKey,
            )
        }
        return result
    }

    internal fun isGroupHeaderTitle(title: String?): Boolean {
        val clean = title?.trim().orEmpty()
        if (clean.isEmpty()) return false
        if (WeChatInAppAccountDetector.isGroupChatTitle(clean)) return true
        if (clean in GROUP_HEADER_EXACT) return true
        if (clean.startsWith("群聊(") || clean.startsWith("群聊（")) return true
        return false
    }

    private fun hasGroupA11yNodeStructure(nodes: List<UiNodeSummary>, maxBubbleY: Int): Boolean {
        if (nodes.isEmpty()) return false
        return nodes.any { n ->
            if (n.bounds.size != 4) return@any false
            val cy = (n.bounds[1] + n.bounds[3]) / 2
            val inHeader = cy in 25..148 && (
                n.desc.contains("群聊信息") ||
                    n.desc.contains("群成员") ||
                    n.res.contains("chatroom", ignoreCase = true)
                )
            val inBody = !n.flags.contains("editable") &&
                n.bounds[1] in 148..maxBubbleY &&
                (n.res.contains("chatroom", ignoreCase = true) || n.res.contains("group_notice", ignoreCase = true))
            inHeader || inBody
        }
    }

    internal fun detectGroupChatInA11yNodes(
        nodes: List<UiNodeSummary>,
        headerNodes: List<UiNodeSummary>,
    ): String? {
        val headerBoxes = headerNodes.map { n ->
            VisibleTextBox(text = n.text.trim(), cls = n.cls, bounds = n.bounds)
        }
        for (h in headerBoxes) {
            if (isGroupHeaderTitle(h.text) || GROUP_HEADER_SUBTITLE_REGEX.matches(h.text.trim())) {
                return h.text
            }
        }
        detectGroupHeaderFromBoxes(headerBoxes)?.let { return it }
        val hasGroupTopNode = nodes.any { n ->
            if (n.bounds.size != 4) return@any false
            val cy = (n.bounds[1] + n.bounds[3]) / 2
            cy in 25..148 && (
                n.desc.contains("群聊信息") ||
                    n.desc.contains("群成员") ||
                    n.res.contains("chatroom", ignoreCase = true)
                )
        }
        if (hasGroupTopNode) {
            return headerBoxes.firstOrNull()?.text.orEmpty()
        }
        val inputTopY = nodes
            .filter { n ->
                n.bounds.size == 4 && n.bounds[1] >= 520 && (
                    n.flags.contains("editable") ||
                        isInputChromeAnchorBox(
                            VisibleTextBox(
                                text = n.text.trim(),
                                cls = n.cls,
                                bounds = n.bounds,
                                fromEditable = false,
                                res = n.res,
                                win = n.win,
                            )
                        )
                    )
            }
            .minOfOrNull { it.bounds[1] } ?: 870
        val maxBubbleY = minOf(870, inputTopY - 8)
        val hasGroupResNode = nodes.any { n ->
            n.bounds.size == 4 &&
                !n.flags.contains("editable") &&
                n.bounds[1] in 148..maxBubbleY &&
                (n.res.contains("chatroom", ignoreCase = true) || n.res.contains("group_notice", ignoreCase = true))
        }
        if (hasGroupResNode) {
            return headerBoxes.firstOrNull()?.text.orEmpty()
        }
        val bodyBoxes = nodesToVisibleBoxes(nodes).filter { b ->
            b.bounds[1] >= 148 && b.bounds[3] <= maxBubbleY &&
                !isNavigationChromeBox(b, maxBubbleY) &&
                !NEW_MSG_PILL_REGEX.matches(b.text)
        }
        if (detectGroupUiStructureInBoxes(bodyBoxes, maxBubbleY)) {
            return headerBoxes.firstOrNull()?.text.orEmpty()
        }
        return null
    }

    private fun detectGroupHeaderFromBoxes(headerBoxes: List<VisibleTextBox>): String? {
        if (headerBoxes.isEmpty()) return null
        val rows = mutableListOf<MutableList<VisibleTextBox>>()
        for (h in headerBoxes.sortedWith(compareBy<VisibleTextBox> { it.bounds[1] }.thenBy { it.bounds[0] })) {
            val cy = (h.bounds[1] + h.bounds[3]) / 2
            val targetRow = rows.firstOrNull { row ->
                val rowCy = (row.first().bounds[1] + row.first().bounds[3]) / 2
                abs(rowCy - cy) <= 25
            }
            if (targetRow != null) {
                targetRow.add(h)
            } else {
                rows.add(mutableListOf(h))
            }
        }
        for (row in rows) {
            val joined = row.sortedBy { it.bounds[0] }.joinToString("") { it.text.trim() }
            if (isGroupHeaderTitle(joined)) {
                return joined
            }
        }
        return null
    }

    private fun detectGroupUiStructureInBoxes(
        bodyBoxes: List<VisibleTextBox>,
        maxBubbleY: Int,
    ): Boolean {
        if (bodyBoxes.isEmpty()) return false
        for (box in bodyBoxes) {
            val txt = box.text.trim()
            if (txt.isEmpty()) continue
            val side = classifySide(box.bounds)
            if (side == ChatBubbleSide.CENTER_SYSTEM && GROUP_SYSTEM_BANNER_MARKERS.any { txt.contains(it) }) {
                return true
            }
            if (box.bounds[1] in 148..maxBubbleY &&
                box.bounds[2] >= 900 &&
                box.bounds[0] >= 560 &&
                txt in GROUP_MENTION_PILL_TEXTS
            ) {
                return true
            }
            if (side != ChatBubbleSide.LEFT_INBOUND && side != ChatBubbleSide.RIGHT_SELF) {
                val isWidePinnedBar = box.bounds[1] in 148..250 && box.bounds[0] <= 180 && box.bounds[2] >= 820
                if (isWidePinnedBar && GROUP_STRUCTURE_MARKERS.any { txt.contains(it) }) {
                    return true
                }
                if (GROUP_STRUCTURE_MARKERS.any { txt == it || txt.startsWith("$it：") || txt.startsWith("$it:") }) {
                    return true
                }
            }
        }
        for (badge in bodyBoxes) {
            val bTxt = badge.text.trim()
            if (bTxt !in GROUP_ROLE_BADGES) continue
            if (badge.bounds[0] !in 120..240 || (badge.bounds[2] - badge.bounds[0]) > 115) continue
            val bCy = (badge.bounds[1] + badge.bounds[3]) / 2
            val hasRowPeer = bodyBoxes.any { peer ->
                if (peer === badge) return@any false
                val pCy = (peer.bounds[1] + peer.bounds[3]) / 2
                abs(pCy - bCy) <= 12 &&
                    peer.bounds[0] >= badge.bounds[2] - 4 &&
                    peer.bounds[0] <= 620
            }
            if (hasRowPeer) return true
        }
        return false
    }

    private fun normalizeTitle(raw: String): String = raw.trim().replace(Regex("\\s+"), " ").lowercase()

    private fun sha256Hex(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
