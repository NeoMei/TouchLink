package com.touchlink.android.wechat

import org.junit.Assert.*
import org.junit.Test

class PatrolRecoveryTest {
    @Test fun repeatedLowConfidenceReceiptRequiresTwoExactServerBoundReads() {
        val text = "前面的问题已经处理好了，如果还需要进一步核对，可以随时告诉我，我们会继续帮忙跟进～"
        val proof = VerifiedOperatorCommand.digest(text)
        val observed = text.replace('～', '~').replace('，', ',')
        val right = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
        val last = WeChatChatBackfillVerifier.ParsedChatItem(
            observed, right, "text", "", intArrayOf(185, 774, 813, 889),
            hasBubbleContainerProof = true, hasCorroboratedConfidence = false,
        )
        val row = OcrLineBlock(observed, last.bounds, provenBubbleSide = 2)
        val parsed = WeChatChatBackfillVerifier.ParsedPrivateChatScreen(
            ok = true, items = listOf(last), observedHeaderTitle = "客户", hasUncertainNoticeOrBubble = true,
            uncertainDetail = WeChatChatBackfillVerifier.PrivateChatUncertainDetail.RIGHT_SELF_LOW_CONF,
        )
        val crop = WeChatOcrChatNavigator.ReceiptReadback("客户", last.bounds.toList(), observed)
        val first = WeChatOcrChatNavigator.WindowOcrFrame(15, "微信", true, emptyList(), listOf(row),
            readAtElapsed = 5000, outgoingReadback = crop)
        val second = first.copy(readAtElapsed = 8400)
        fun valid(next: WeChatOcrChatNavigator.WindowOcrFrame = second,
                  after: WeChatChatBackfillVerifier.ParsedPrivateChatScreen = parsed,
                  digest: String? = proof, expected: String = text) =
            PatrolRecovery.confirmedRepeatedReceipt(first, next, parsed, after, "客户", expected, digest)
        assertTrue(valid())
        assertFalse(valid(next = second.copy(outgoingReadback = null)))
        assertFalse(valid(next = second.copy(outgoingReadback = crop.copy(text = observed + "不"))))
        assertFalse(valid(next = second.copy(outgoingReadback = crop.copy(name = "另一人"))))
        assertFalse(valid(next = second.copy(outgoingReadback = crop.copy(bounds = listOf(1,2,3,4)))))
        val blurred = parsed.copy(items = listOf(last.copy(text = observed.replace("继续", "继读"))))
        assertTrue(PatrolRecovery.confirmedRepeatedReceipt(first, second, blurred, blurred, "客户", text, proof))
        assertFalse(PatrolRecovery.confirmedTerminalReceipt(parsed, first.blocks, text, proof))
        assertFalse(valid(digest = null))
        assertFalse(valid(digest = proof.reversed()))
        assertFalse(valid(next = first))
        assertFalse(valid(next = second.copy(readAtElapsed = 21000)))
        assertFalse(valid(next = second.copy(windowId = 16)))
        assertFalse(valid(next = second.copy(osWindowUserMatchPrimary = false)))
        assertFalse(valid(next = second.copy(blocks = listOf(row.copy(provenBubbleSide = 1)))))
        assertFalse(valid(next = second.copy(blocks = first.blocks + OcrLineBlock("新消息", intArrayOf(182,890,430,895)))))
        assertFalse(valid(after = parsed.copy(observedHeaderTitle = "另一人")))
        assertFalse(valid(after = parsed.copy(isGroupDetected = true)))
        for (changed in listOf(last.copy(isSystemNotice = true), last.copy(hasBubbleContainerProof = false),
            last.copy(side = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND),
            last.copy(bounds = intArrayOf(180, 741, 813, 889)), last.copy(text = text),
            last.copy(text = observed + "不"), last.copy(text = observed.dropLast(1)))) {
            assertFalse(valid(after = parsed.copy(items = listOf(changed))))
        }
        for (other in listOf(text.replace("已经", "尚未"), text.replace("核对", "确认"), text + "1",
            text.dropLast(1), text.take(20))) {
            assertFalse(valid(expected = other, digest = VerifiedOperatorCommand.digest(other)))
        }
    }


    @Test fun oldSelfWarningRequiresTwoMatchingCurrentInboundReads() {
        val text = "再次核对的客户消息"
        val hash = VerifiedOperatorCommand.digest(text)
        val side = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
        val last = WeChatChatBackfillVerifier.ParsedChatItem(text, side, "text", "",
            intArrayOf(185, 820, 535, 889), hasBubbleContainerProof = true)
        val self = last.copy(text = "之前的己方文字", side = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF,
            hasCorroboratedConfidence = false, bounds = intArrayOf(455,560,805,710))
        val parsed = WeChatChatBackfillVerifier.ParsedPrivateChatScreen(
            ok = true, items = listOf(self, last), observedHeaderTitle = "客户", hasUncertainNoticeOrBubble = true,
            uncertainDetail = WeChatChatBackfillVerifier.PrivateChatUncertainDetail.RIGHT_SELF_LOW_CONF)
        val blocks = listOf(OcrLineBlock(self.text,self.bounds,provenBubbleSide=2),
            OcrLineBlock(last.text,last.bounds,provenBubbleSide=1))
        val first = WeChatOcrChatNavigator.WindowOcrFrame(15,"微信",true,emptyList(),blocks,readAtElapsed=5000)
        val second = first.copy(readAtElapsed=7000)
        fun check(prev: WeChatOcrChatNavigator.WindowOcrFrame = first,
                  next: WeChatOcrChatNavigator.WindowOcrFrame = second,
                  before: WeChatChatBackfillVerifier.ParsedPrivateChatScreen = parsed,
                  after: WeChatChatBackfillVerifier.ParsedPrivateChatScreen = parsed,
                  digest: String? = hash, currentInbound: Boolean = true) =
            PatrolRecovery.confirmedRepeatedInbound(prev, next, before, after, "客户", text, digest, currentInbound)
        assertTrue(check())
        assertFalse(check(currentInbound = false))
        assertFalse(check(digest = null))
        assertFalse(check(digest = hash.reversed()))
        assertFalse(check(next = first))
        assertFalse(check(prev = first.copy(osWindowUserMatchPrimary = false)))
        assertFalse(check(next = second.copy(windowId = 16)))
        assertFalse(check(next = second.copy(readAtElapsed = 30000)))
        assertFalse(check(next = second.copy(blocks = blocks + OcrLineBlock("新消息",intArrayOf(200,890,485,894)))))
        for (bad in listOf(parsed.copy(isGroupDetected=true), parsed.copy(hasUncertainInboundBoundary=true),
            parsed.copy(hasLowConfidenceInbound=true), parsed.copy(observedHeaderTitle="另一人"),
            parsed.copy(items=listOf(self, last.copy(hasBubbleContainerProof=false))),
            parsed.copy(items=listOf(self, last.copy(text=text+"改"))), parsed.copy(items=listOf(self, last, self)))) {
            assertFalse(check(before = bad))
            assertFalse(check(after = bad))
        }
    }

    @Test fun liveChatGetsFirstReadWithoutCarryingProofIntoAnotherRound() {
        val visits = ManagedContactReconcileTracker()
        val ids = listOf("operator", "customer")
        visits.syncEpoch("s", 1, "before", true)
        visits.markReconciled("customer")
        visits.syncEpoch("s", 1, "after-live", true)
        fun next(id: String?) = visits.nextPendingContactId(ids, 1000L, currentCustomerId = id)
        assertEquals("customer", next("customer"))
        assertFalse(visits.isComplete(ids))
        assertEquals("operator", next("unknown"))
        assertEquals("operator", next(null))
        visits.recordAttempt("customer", 900L)
        assertEquals("operator", next("customer"))
        visits.markReconciled("customer")
        assertEquals("operator", visits.nextPendingContactId(ids, 60_000L, currentCustomerId = "customer"))
        assertFalse(visits.isComplete(ids))
        visits.markReconciled("operator")
        assertTrue(visits.isComplete(ids))
        assertNull(next("customer"))
    }

    @Test fun keepOnlyAcknowledgedIncomingTextForAnotherRead() {
        fun keep(count: Int = 1, accepted: Int = 1, text: Boolean = true, pending: Boolean = true) =
            PatrolRecovery.keepForReconcileRead(pending, text, count, accepted)
        assertTrue(keep())
        assertFalse(keep(2, 1))
        assertFalse(keep(0, 0))
        assertFalse(keep(text = false))
        assertFalse(keep(pending = false))
    }

    @Test fun noRoundMeansNoHomeDetourEvenWhenLocalCleanFlagWasReset() {
        assertFalse(PatrolRecovery.mayReturnHome(true, false, 1, 1))
        assertFalse(PatrolRecovery.mayReturnHomeAfterReconcile(true, 1, 1, pending = false))
        assertFalse(PatrolRecovery.mayReturnHomeAfterReconcile(true, 0, 0, pending = false))
        assertTrue(PatrolRecovery.mayReturnHomeAfterReconcile(true, 1, 1, pending = true))
    }

    @Test fun replyWaitDoesNotConsumeAnIdleTimeoutOrBlockReconciliation() {
        assertFalse(PatrolRecovery.idleExitDue(19_000, waitingForReply = true))
        assertFalse(PatrolRecovery.idleExitDue(44_999, waitingForReply = true))
        assertTrue(PatrolRecovery.idleExitDue(45_000, waitingForReply = true))
        assertTrue(PatrolRecovery.idleExitDue(18_000, waitingForReply = false))
        assertFalse(PatrolRecovery.idleExitDue(17_999, waitingForReply = false))
    }

    @Test fun aLiveRoundReservesTimeForSixReadsWithoutAddingAttempts() {
        val tracker = ManagedContactReconcileTracker()
        val ids = listOf("a", "b")
        tracker.syncEpoch("sub", 2, "live", true)
        tracker.markReconciled("b")
        val started = 10_000L
        var now = started
        fun next(at: Long) = tracker.nextPendingContactId(ids, at, hasLiveInbound = true)
        assertEquals("a", next(now))
        for (delay in listOf(15_000L, 15_000L, 60_000L, 120_000L, 180_000L)) {
            now += 45_000L // navigation and slow OCR
            tracker.recordAttempt("a", now)
            now += delay
            assertNull(next(now - 1))
            assertEquals("a", next(now))
        }
        tracker.recordAttempt("a", now + 45_000L)
        assertTrue(now + 45_000L - started < 12 * 60_000L)
        assertNull(next(now + 1_000_000L))
        assertFalse(tracker.isComplete(ids))
        tracker.syncEpoch("sub", 2, "next", true)
        assertEquals("a", next(now + 50_000L))
    }

    @Test fun aSlowPatrolReadStillRequiresTheSameLiveWindow() {
        assertTrue(PatrolRecovery.PATROL_OCR_MS in 10_000L..15_000L)
        assertTrue(PatrolRecovery.usableScan(10,10,10,true,false))
        assertFalse(PatrolRecovery.usableScan(10,11,11,true,false))
        assertFalse(PatrolRecovery.usableScan(10,10,null,true,false))
        assertFalse(PatrolRecovery.usableScan(10,10,11,true,false))
        assertFalse(PatrolRecovery.usableScan(10,10,10,false,false))
        assertFalse(PatrolRecovery.usableScan(10,10,10,true,true))
    }

    @Test fun exactReceiptIsolatedFromOlderCardNeverCoversAnotherBubble() {
        val text = "已确认这条消息，请告诉我你方便的时间，谢谢！"
        val proof = VerifiedOperatorCommand.digest(text)
        val right = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
        val left = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
        val item = WeChatChatBackfillVerifier.ParsedChatItem(
            text, right, "text", "", intArrayOf(225,755,830,881), hasBubbleContainerProof = true,
        )
        val old = item.copy(text="旧卡片", side=left, bounds=intArrayOf(182,320,490,687), hasCorroboratedConfidence=false)
        val blocks = listOf(OcrLineBlock(old.text, old.bounds), OcrLineBlock(text, item.bounds, provenBubbleSide=2))
        val frame = WeChatChatBackfillVerifier.ParsedPrivateChatScreen(
            ok=true, items=listOf(old,item), hasUncertainInboundBoundary=true, hasLowConfidenceInbound=true,
            uncertainDetail=WeChatChatBackfillVerifier.PrivateChatUncertainDetail.LEFT_INBOUND_LOW_CONF,
        )
        fun valid(f: WeChatChatBackfillVerifier.ParsedPrivateChatScreen=frame, b: List<OcrLineBlock> = blocks,
                  p: String?=proof) = PatrolRecovery.confirmedTerminalReceipt(f,b,text,p)
        val inbound = item.copy(side=left, text="请问现在能收到吗", bounds=intArrayOf(180,835,602,881))
        val live = frame.copy(items=listOf(old,inbound))
        val liveBlocks = listOf(blocks.first(),OcrLineBlock(inbound.text,inbound.bounds,provenBubbleSide=1))
        val digest = VerifiedOperatorCommand.digest(inbound.text)
        assertTrue(PatrolRecovery.confirmedLiveText(live,liveBlocks,inbound.text,digest))
        val observed = inbound.copy(bounds=intArrayOf(189,869,812,888))
        val observedFrame = live.copy(items=listOf(old,observed))
        val avatar = OcrLineBlock("图", intArrayOf(32,856,128,901))
        fun checkAvatar(vararg extras: OcrLineBlock) = PatrolRecovery.confirmedLiveText(observedFrame,
            listOf(blocks.first(),OcrLineBlock(observed.text,observed.bounds,provenBubbleSide=1))+extras,
            observed.text,digest)
        val overlap = observedFrame.copy(items = listOf(old,
            old.copy(bounds=avatar.boundsNorm, hasBubbleContainerProof=false), observed))
        val source = listOf(blocks.first(), avatar, OcrLineBlock(observed.text,observed.bounds,provenBubbleSide=1))
        assertTrue(PatrolRecovery.confirmedLiveText(overlap,source,inbound.text,digest))
        assertFalse(PatrolRecovery.confirmedLiveText(overlap,source-avatar,inbound.text,digest))
        assertTrue(checkAvatar(avatar))
        assertFalse(checkAvatar(avatar,avatar))
        assertFalse(checkAvatar(avatar.copy(provenBubbleSide=1)))
        assertFalse(checkAvatar(avatar.copy(hasBubbleContainerProof=true)))
        assertFalse(checkAvatar(avatar.copy(boundsNorm=intArrayOf(32,892,128,937))))
        assertFalse(checkAvatar(avatar.copy(boundsNorm=intArrayOf(185,856,281,901))))
        assertFalse(checkAvatar(avatar,OcrLineBlock("新消息",intArrayOf(185,889,400,895))))
        assertFalse(PatrolRecovery.confirmedLiveText(live,liveBlocks,inbound.text,null))
        assertFalse(PatrolRecovery.confirmedLiveText(live,liveBlocks,inbound.text+"不",digest))
        assertFalse(PatrolRecovery.confirmedLiveText(live,blocks,inbound.text,digest))
        assertFalse(PatrolRecovery.confirmedLiveText(live,liveBlocks+OcrLineBlock("新来信",intArrayOf(180,882,489,890)),inbound.text,digest))
        val media = HistoryMediaBoundaryObservation(
            HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, 1, 1080, 2376, intArrayOf(), intArrayOf(),
            intArrayOf(), old.bounds, false, 30, intArrayOf(), intArrayOf(),
            hasUnexplainedContentBelowMedia = true, hasInputBarStructure = true, coveredSelfTopNorm = 755,
        )
        fun withMedia(m: HistoryMediaBoundaryObservation) =
            listOf(blocks.first().copy(historyMediaBoundaryObservation=m), blocks.last())
        assertTrue(valid(b=withMedia(media)))
        assertFalse(valid(b=withMedia(media.copy(coveredSelfTopNorm=null))))
        assertFalse(valid(b=withMedia(media.copy(coveredSelfTopNorm=744))))
        assertFalse(valid(b=withMedia(media.copy(candidateCount=2))))
        assertTrue(valid())
        assertFalse(valid(p=null))
        assertFalse(valid(p=proof.reversed()))
        assertFalse(valid(frame.copy(isGroupDetected=true)))
        assertFalse(valid(frame.copy(items=listOf(old,item.copy(text=text+"不")))))
        assertFalse(valid(frame.copy(items=listOf(old,item.copy(hasBubbleContainerProof=false)))))
        assertFalse(valid(frame.copy(items=listOf(old,item.copy(hasCorroboratedConfidence=false)))))
        assertFalse(valid(frame.copy(items=listOf(old,item.copy(side=left)))))
        assertFalse(valid(frame.copy(items=listOf(old,item,old))))
        assertFalse(valid(b=blocks+OcrLineBlock("新消息",intArrayOf(185,884,400,895))))
        assertFalse(valid(b=blocks+OcrLineBlock("其他",intArrayOf(185,765,351,821),provenBubbleSide=1)))
    }

    @Test fun verifiedInboundSequenceRequiresExactOrderAndNothingNewer() {
        val items = listOf("第一条客户消息", "第二条客户消息", "第三条客户消息").mapIndexed { i, text ->
            WeChatChatBackfillVerifier.ParsedChatItem(
                text, WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND, "text", "",
                intArrayOf(185, 540+i*130, 510, 565+i*130),
                hasBubbleContainerProof = true, hasCorroboratedConfidence = i != 0,
            )
        }
        val blocks = items.map { OcrLineBlock(it.text, it.bounds) }
        val proof = VerifiedOperatorCommand.digest(items.joinToString("") { VerifiedOperatorCommand.digest(it.text) })
        val frame = WeChatChatBackfillVerifier.ParsedPrivateChatScreen(
            ok = true, items = items, hasLowConfidenceInbound = true,
        )
        fun check(f: WeChatChatBackfillVerifier.ParsedPrivateChatScreen = frame, b: List<OcrLineBlock> = blocks,
                  p: String? = proof) = PatrolRecovery.confirmedInboundSequence(f, b, p)
        assertTrue(check())
        assertFalse(check(p = null))
        assertFalse(check(p = proof.reversed()))
        assertFalse(check(frame.copy(isGroupDetected = true)))
        assertFalse(check(frame.copy(hasUncertainInboundBoundary = true)))
        assertFalse(check(frame.copy(items = items.reversed())))
        assertFalse(check(frame.copy(items = items.drop(1))))
        assertFalse(check(frame.copy(items = items.dropLast(1)+items.last().copy(hasCorroboratedConfidence=false))))
        assertFalse(check(b = blocks+OcrLineBlock("新消息", intArrayOf(200,840,540,860))))
    }

    @Test fun serverInboundOrderSurvivesInterveningProvenSelfRowsOnly() {
        val left = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
        val right = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
        val items = (0..4).map { i ->
            val inbound = i % 2 == 0
            WeChatChatBackfillVerifier.ParsedChatItem(
                "测试内容$i", if (inbound) left else right, "text", "",
                intArrayOf(if (inbound) 185 else 525, 430 + i*105, if (inbound) 475 else 820, 465 + i*105),
                hasBubbleContainerProof = true, hasCorroboratedConfidence = inbound,
            )
        }
        val proof = VerifiedOperatorCommand.digest(items.filter { it.side == left }.joinToString("") {
            VerifiedOperatorCommand.digest(it.text)
        })
        val blocks = items.map { OcrLineBlock(it.text, it.bounds) }
        val parsed = WeChatChatBackfillVerifier.ParsedPrivateChatScreen(
            ok = true, items = items, hasUncertainNoticeOrBubble = true,
            uncertainDetail = WeChatChatBackfillVerifier.PrivateChatUncertainDetail.RIGHT_SELF_LOW_CONF,
        )
        fun valid(rows: List<WeChatChatBackfillVerifier.ParsedChatItem> = items,
                  b: List<OcrLineBlock> = blocks, p: String? = proof) =
            PatrolRecovery.confirmedInboundSequence(parsed.copy(items = rows), b, p)
        assertTrue(valid())
        assertFalse(valid(p = null))
        assertFalse(valid(p = proof.reversed()))
        assertFalse(valid(items.drop(1)))
        assertFalse(valid(items + items.first()))
        assertFalse(valid(items + items[1]))
        assertFalse(valid(items.toMutableList().apply { this[2] = this[2].copy(text = "另一条") }))
        for (bad in listOf(items[1].copy(side = left), items[1].copy(msgType = "image"),
            items[1].copy(hasBubbleContainerProof = false), items[1].copy(bounds = items[2].bounds),
            items[1].copy(side = WeChatChatBackfillVerifier.ChatBubbleSide.AMBIGUOUS))) {
            assertFalse(valid(items.toMutableList().apply { this[1] = bad }))
        }
        assertFalse(valid(b = blocks + OcrLineBlock("更新", intArrayOf(200,887,480,894))))
    }

    @Test fun fallbackRequiresIdleVerifiedSurfaceAndDoesNotRefreshOldNotifications() {
        fun allowed(pkgs: List<String>, age: Long = 61_000L, bound: Boolean = true) =
            PatrolRecovery.canStartIdleScan(pkgs, "own", "home", age, bound)
        assertTrue(PatrolRecovery.canReturnFromIdleLaunch(5000, 1000, true, false))
        assertFalse(PatrolRecovery.canReturnFromIdleLaunch(5000, 0, true, false))
        assertFalse(PatrolRecovery.canReturnFromIdleLaunch(15000, 1000, true, false))
        assertFalse(PatrolRecovery.canReturnFromIdleLaunch(5000, 1000, false, false))
        assertFalse(PatrolRecovery.canReturnFromIdleLaunch(5000, 1000, true, true))
        assertTrue(allowed(listOf("own")))
        assertTrue(allowed(listOf("home")))
        assertFalse(allowed(emptyList()))
        assertFalse(allowed(listOf("home", "other")))
        assertFalse(allowed(listOf("fake.launcher")))
        assertFalse(allowed(listOf("own"), 40_000L))
        assertFalse(allowed(listOf("own"), bound = false))
        assertTrue(PatrolRecovery.acceptWake(100_000, 79_000, true, 0, false))
        assertFalse(PatrolRecovery.acceptWake(100_000, 39_000, true, 0, false))
        assertFalse(PatrolRecovery.acceptWake(100_000, 100_001, true, 0, false))
        assertFalse(PatrolRecovery.acceptWake(100_000, 99_000, true, 999, false))
        assertFalse(PatrolRecovery.acceptWake(100_000, 99_000, false, 0, false))
        assertFalse(PatrolRecovery.acceptWake(100_000, 99_000, true, 0, true))
    }

    private fun manualAfter(observed: String, expected: String, preview: String = expected): Boolean {
        val anchor = WeChatChatBackfillVerifier.ParsedChatItem(
            observed, WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF, "text", "",
            intArrayOf(210, 200, 810, 500), hasBubbleContainerProof = true, hasCorroboratedConfidence = true,
        )
        val manual = anchor.copy(text = "测试", bounds = intArrayOf(520, 550, 810, 610))
        val items = listOf(anchor, manual)
        return PatrolRecovery.confirmedAnchoredManualSelfTail(
            WeChatChatBackfillVerifier.ParsedPrivateChatScreen(ok = true, items = items),
            items.map { OcrLineBlock(it.text, it.bounds) }, preview, VerifiedOperatorCommand.digest(expected),
        )
    }

    @Test fun matchingBoilerplateDoesNotProveDifferentReply() {
        val prefix = "这是用于自动化测试的示例内容".repeat(2)
        assertFalse(manualAfter(prefix + "申请已经通过请留意进度", prefix + "请补充所需材料再提交"))
    }

    @Test fun manualAnchorRespectsNegation() {
        val prefix = "用于测试的长消息".repeat(4)
        assertFalse(manualAfter(prefix + "可以", prefix + "不可以"))
    }

    @Test fun truncatedManualAnchorRequiresFullTailProof() {
        val preview = "示例".repeat(80)
        val full = preview + "测试甲"
        assertTrue(manualAfter(full, full, preview))
        assertFalse(manualAfter(preview + "测试乙", full, preview))
        assertFalse(manualAfter(preview, full, preview))
    }

    @Test fun longMultiLineRightSelfAnchorToleratesSmallWholeBubbleOcrNoise() {
        val expected = "您好，关于您咨询的订单进度和售后处理方案，我已经为您登记并核对完毕，预计今天下午安排专员跟进回电，请您保持电话畅通，如有补充资料也可以直接发给我。"
        val ocrNoisy = "您好关于您咨询的订单进度和售后处理方案，我已为您登记并核对完毕，预计今天下午安排专员跟进回电，请您保持电话畅通如有补充资料也可直接发给我"
        assertTrue(manualAfter(ocrNoisy, expected))
    }

    @Test fun unconfirmedOrEmptyOcrNeverTriggersEarlyExit() {
        assertFalse(PatrolRecovery.mayReturnHome(true, true, 0, 0))
        assertFalse(PatrolRecovery.mayReturnHome(true, true, 2, 1))
        assertFalse(PatrolRecovery.mayReturnHome(true, true, 1, 0))
        assertTrue(PatrolRecovery.mayReturnHome(true, true, 1, 1))
        assertFalse(PatrolRecovery.mayReturnHome(false, true, 1, 1))
        assertFalse(PatrolRecovery.mayReturnHome(true, false, 1, 1))
    }

    @Test fun inboundRequiresCurrentVerifiedWindowRegardlessOfHomeCount() {
        for (bits in 0..31) {
            assertEquals(bits == 15, PatrolRecovery.mayFlush(
                bits and 1 != 0, bits and 2 != 0, bits and 4 != 0, bits and 8 != 0, bits and 16 != 0,
            ))
        }
        assertFalse(PatrolRecovery.freshWake(10, 11))
        assertFalse(PatrolRecovery.freshWake(70_001, 10_000))
        assertTrue(PatrolRecovery.freshWake(70_000, 10_000))
    }

    @Test fun retryOnlyForAuthorizedUnboundListenerWithCooldown() {
        assertFalse(PatrolRecovery.shouldRebind(false, false, 60_000, 60_000))
        assertFalse(PatrolRecovery.shouldRebind(true, true, 60_000, 60_000))
        assertFalse(PatrolRecovery.shouldRebind(true, false, 4_499, 60_000))
        assertFalse(PatrolRecovery.shouldRebind(true, false, 60_000, 29_999))
        assertTrue(PatrolRecovery.shouldRebind(true, false, 4_500, 30_000))
    }

    @Test fun flappingBindingKeepsToggleCooldownButMayStillRequestLightweightRecovery() {
        assertEquals(PatrolRecovery.NotificationRebindStrategy.NONE,
            PatrolRecovery.nextRebindStrategy(true, false, 90_000, 6_000, 12_000, 1))
        assertEquals(PatrolRecovery.NotificationRebindStrategy.REQUEST_REBIND,
            PatrolRecovery.nextRebindStrategy(true, false, 114_000, 30_000, 36_000, 1))
        assertEquals(PatrolRecovery.NotificationRebindStrategy.NONE,
            PatrolRecovery.nextRebindStrategy(false, false, 180_000, 60_000, 90_000, 3))
    }

    @Test fun notificationRebindEscalatesToComponentToggleAfterLightweightAttempt() {
        // Unauthorized or already connected never triggers recovery.
        assertEquals(
            PatrolRecovery.NotificationRebindStrategy.NONE,
            PatrolRecovery.nextRebindStrategy(false, false, 60_000, 60_000, 60_000, 0),
        )
        assertEquals(
            PatrolRecovery.NotificationRebindStrategy.NONE,
            PatrolRecovery.nextRebindStrategy(true, true, 60_000, 60_000, 60_000, 0),
        )
        // Wait for startup grace period before first attempt.
        assertEquals(
            PatrolRecovery.NotificationRebindStrategy.NONE,
            PatrolRecovery.nextRebindStrategy(true, false, 4_499, 60_000, 60_000, 0),
        )
        // Attempt 1: lightweight requestRebind().
        assertEquals(
            PatrolRecovery.NotificationRebindStrategy.REQUEST_REBIND,
            PatrolRecovery.nextRebindStrategy(true, false, 4_500, 60_000, 60_000, 0),
        )
        // Wait 6s after lightweight attempt before escalating to component toggle.
        assertEquals(
            PatrolRecovery.NotificationRebindStrategy.NONE,
            PatrolRecovery.nextRebindStrategy(true, false, 10_499, 5_999, 60_000, 1),
        )
        // Attempt 2: escalate to component toggle when requestRebind() did not connect.
        assertEquals(
            PatrolRecovery.NotificationRebindStrategy.TOGGLE_COMPONENT_AND_REBIND,
            PatrolRecovery.nextRebindStrategy(true, false, 10_500, 6_000, 60_000, 1),
        )
        // Attempt 3 within 30s of attempt 2 waits for cooldown.
        assertEquals(
            PatrolRecovery.NotificationRebindStrategy.NONE,
            PatrolRecovery.nextRebindStrategy(true, false, 40_499, 29_999, 29_999, 2),
        )
        // Attempt 3 after 30s (but <60s since toggle) uses lightweight requestRebind().
        assertEquals(
            PatrolRecovery.NotificationRebindStrategy.REQUEST_REBIND,
            PatrolRecovery.nextRebindStrategy(true, false, 40_500, 30_000, 30_000, 2),
        )
        // Attempt 4 after 60s since toggle can toggle component again.
        assertEquals(
            PatrolRecovery.NotificationRebindStrategy.TOGGLE_COMPONENT_AND_REBIND,
            PatrolRecovery.nextRebindStrategy(true, false, 70_500, 30_000, 60_000, 3),
        )
        // Failure banner/alert waits until component-toggle fallback has also failed (attempt >= 3).
        assertFalse(PatrolRecovery.hasRebindFailed(true, false, 0))
        assertFalse(PatrolRecovery.hasRebindFailed(true, false, 1))
        assertFalse(PatrolRecovery.hasRebindFailed(true, false, 2))
        assertTrue(PatrolRecovery.hasRebindFailed(true, false, 3))
        assertFalse(PatrolRecovery.hasRebindFailed(true, true, 3))
        assertFalse(PatrolRecovery.hasRebindFailed(false, false, 3))
    }

    @Test fun reconcileReturnHomeAllowsZeroCandidatesOnlyForReconcileVisit() {
        assertFalse(PatrolRecovery.mayReturnHomeAfterReconcile(false, 0, 0, true))
        assertTrue(PatrolRecovery.mayReturnHomeAfterReconcile(true, 0, 0, true))
        assertFalse(PatrolRecovery.mayReturnHomeAfterReconcile(true, 2, 1, true))
        assertTrue(PatrolRecovery.mayReturnHomeAfterReconcile(true, 2, 2, true))
    }

    @Test fun managedContactReconcileTrackerEnforcesEpochCompletenessAndRetries() {
        val tracker = ManagedContactReconcileTracker()
        val expected = listOf("quukk2026", "DianDianMusic")
        assertFalse(tracker.isActive())
        assertFalse(tracker.isComplete(expected))

        tracker.syncEpoch("sub_1", 2, "v2:r:2026-12-31T09:40:00+00:00", needsUnreadReconcile = true)
        assertTrue(tracker.isActive())
        assertEquals("quukk2026", tracker.nextPendingContactId(expected, 10_000L))

        // Attempt backoff respects cooldown and advances to next contact while cooling down
        tracker.recordAttempt("quukk2026", 10_000L)
        assertEquals("DianDianMusic", tracker.nextPendingContactId(expected, 15_000L))
        assertEquals("quukk2026", tracker.nextPendingContactId(expected, 25_000L))

        // Marking one contact reconciled is NOT complete yet
        tracker.markReconciled("quukk2026")
        assertFalse(tracker.isComplete(expected))
        assertFalse(tracker.shouldSendScopedClean(expected, 26_000L))
        assertEquals("DianDianMusic", tracker.nextPendingContactId(expected, 26_000L))

        // Marking all expected contacts reconciled unlocks scoped clean
        tracker.markReconciled("DianDianMusic")
        assertTrue(tracker.isComplete(expected))
        assertEquals(listOf("DianDianMusic", "quukk2026"), tracker.reconciledIdsSnapshot())
        assertTrue(tracker.shouldSendScopedClean(expected, 27_000L))

        // Resend throttle after sending
        tracker.markScopedCleanAttempt(27_000L)
        assertFalse(tracker.shouldSendScopedClean(expected, 35_000L))
        assertTrue(tracker.shouldSendScopedClean(expected, 42_000L))

        // Adding a new expected contact invalidates completeness until visited
        assertFalse(tracker.isComplete(expected + "new_cust_3"))

        // Server clearing needs_unread_reconcile resets tracker so future reconcile starts fresh
        tracker.syncEpoch("sub_1", 2, "v2:r:2026-12-31T09:40:00+00:00", needsUnreadReconcile = false)
        assertFalse(tracker.isActive())
        tracker.syncEpoch("sub_1", 2, "v2:r:2026-12-31T09:40:00+00:00", needsUnreadReconcile = true)
        assertFalse(tracker.isComplete(expected))

        // Epoch change resets progress and bounds max retries per epoch
        tracker.markReconciled("quukk2026")
        tracker.syncEpoch("sub_1", 2, "v2:r:2026-12-31T09:55:00+00:00", needsUnreadReconcile = true)
        assertFalse(tracker.isComplete(listOf("quukk2026")))
        tracker.recordAttempt("quukk2026", 100_000L)
        tracker.recordAttempt("quukk2026", 120_000L)
        tracker.recordAttempt("quukk2026", 140_000L)
        assertNull(tracker.nextPendingContactId(listOf("quukk2026"), 200_000L, maxAttemptsPerEpoch = 3))
    }

    @Test fun longReplyRequiresTheEntireServerTail() {
        val preview = "长".repeat(160)
        val digest = VerifiedOperatorCommand.digest(preview + "末尾")
        assertTrue(PatrolRecovery.matchesServerTail(preview + "末尾", preview, digest))
        assertFalse(PatrolRecovery.matchesServerTail(preview + "不同", preview, digest))
        assertFalse(PatrolRecovery.matchesServerTail(preview, preview, digest))
        assertFalse(PatrolRecovery.matchesServerTail(preview, preview, null))
        assertTrue(PatrolRecovery.matchesServerTail("短消息", "短消息", null))
    }

    @Test fun directVisitsDoNotInventUnreadEvidence() {
        assertFalse(PatrolRecovery.explicitUnread(true, true, 0, false))
        assertTrue(PatrolRecovery.explicitUnread(true, true, 1, false))
        assertTrue(PatrolRecovery.explicitUnread(true, true, 0, true))
        assertTrue(PatrolRecovery.explicitUnread(true, false, 0, false))
    }

    @Test fun retryBudgetRecoversAndOpenedChatsCannotBeSilentlySkipped() {
        val tracker = ManagedContactReconcileTracker()
        tracker.syncEpoch("s", 2, "epoch", true)
        val ids = listOf("a")
        repeat(3) { tracker.recordAttempt("a", 10_000L + it * 15_000L) }
        assertNull(tracker.nextPendingContactId(ids, 159_999L))
        assertEquals("a", tracker.nextPendingContactId(ids, 160_000L))
        tracker.beginVisit("a")
        assertTrue(tracker.hasUnresolvedVisit())
        tracker.markReconciled("a")
        assertTrue(tracker.isComplete(ids))
        tracker.beginVisit("a")
        assertFalse(tracker.isComplete(ids))
        tracker.syncEpoch("s", 2, "epoch2", true)
        assertFalse(tracker.hasUnresolvedVisit())
        assertFalse(tracker.isComplete(ids))
    }

    @Test fun incompleteManagerAndCustomerTailsRemainPending() {
        val item = WeChatChatBackfillVerifier.ParsedChatItem(
            "fixture", WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND, "text", "", intArrayOf(120, 300, 400, 340),
        )
        val receipt = item.copy(text = "[005] 已交还", side = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF)
        val parsed = WeChatChatBackfillVerifier.ParsedPrivateChatScreen(ok = true)
        assertFalse(PatrolRecovery.managerTailConfirmed(emptyList()))
        assertFalse(PatrolRecovery.managerTailConfirmed(listOf(receipt)))
        assertFalse(PatrolRecovery.managerTailConfirmed(listOf(receipt, item)))
        assertFalse(PatrolRecovery.managerTailConfirmed(listOf(item, receipt.copy(hasCorroboratedConfidence = false))))
        assertTrue(PatrolRecovery.managerTailConfirmed(listOf(item, receipt)))
        assertFalse(PatrolRecovery.reliableTail(parsed, emptyList()))
        val confirmed = parsed.copy(items = listOf(item))
        assertFalse(PatrolRecovery.reliableTail(confirmed.copy(hasLowConfidenceInbound = true), emptyList()))
        assertFalse(PatrolRecovery.reliableTail(confirmed.copy(hasUncertainInboundBoundary = true), emptyList()))
        assertFalse(PatrolRecovery.reliableTail(confirmed.copy(isGroupDetected = true), emptyList()))
        assertTrue(PatrolRecovery.reliableTail(confirmed, emptyList()))
    }

    @Test fun managerRetryRequiresRecentEvidenceWhileReconciling() {
        val now = 100_000L
        assertTrue(PatrolRecovery.managerReadOnly(true, true, now, null, null))
        assertTrue(PatrolRecovery.managerReadOnly(true, false, now, null, null))
        assertFalse(PatrolRecovery.managerReadOnly(true, false, now, null, now - 60_000L))
        assertFalse(PatrolRecovery.managerReadOnly(true, true, now, now - 10_000L, null))
        assertTrue(PatrolRecovery.managerReadOnly(true, false, now, now - 60_001L, now + 1))
        assertFalse(PatrolRecovery.managerReadOnly(false, false, now, null, null))
    }

    @Test fun releaseNeedsExactServerReceiptAndSameTwoLatestBubbles() {
        val anchor = WeChatChatBackfillVerifier.ParsedChatItem(
            "示例", WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND, "text", "",
            intArrayOf(180, 810, 340, 829), hasBubbleContainerProof = true,
        )
        val release = anchor.copy(text = "交还 003", bounds = intArrayOf(180, 870, 340, 888))
        val proof = VerifiedOperatorCommand.submissionDigest("sub", 4, anchor.text, release.text, "")
        val frame = WeChatChatBackfillVerifier.ParsedPrivateChatScreen(
            ok = true, items = listOf(anchor, release), hasUncertainNoticeOrBubble = true,
            uncertainDetail = WeChatChatBackfillVerifier.PrivateChatUncertainDetail.RIGHT_SELF_LOW_CONF,
        )
        val rows = frame.items.map { OcrLineBlock(it.text, it.bounds, hasBubbleContainerProof = true, provenBubbleSide = 1) }
        fun accepted(f: WeChatChatBackfillVerifier.ParsedPrivateChatScreen = frame,
                     digest: String? = proof, blocks: List<OcrLineBlock> = rows) =
            PatrolRecovery.confirmedRelease(f, blocks, "sub", 4, digest)
        assertTrue(accepted())
        assertFalse(accepted(digest = null))
        assertFalse(accepted(digest = "a".repeat(64)))
        assertFalse(accepted(frame.copy(hasLowConfidenceInbound = true)))
        assertFalse(accepted(frame.copy(items = listOf(anchor.copy(text = "不同"), release))))
        assertFalse(accepted(frame.copy(items = listOf(anchor, release.copy(text = "交还 004")))))
        assertFalse(accepted(frame.copy(items = listOf(anchor, release.copy(hasCorroboratedConfidence = false)))))
        assertFalse(accepted(frame.copy(items = listOf(anchor, release, anchor))))
        assertFalse(accepted(blocks = rows + OcrLineBlock("新行", intArrayOf(150, 890, 190, 900))))
        assertFalse(PatrolRecovery.confirmedRelease(frame, rows, "sub", 5, proof))
    }

    @Test fun wrappedReceiptRequiresFullProofAndOneCorroboratedInternalLine() {
        val start = WeChatChatBackfillVerifier.ParsedChatItem(
            "测试订单内容已保存，", WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF, "text", "",
            intArrayOf(171, 746, 807, 840), hasBubbleContainerProof = true,
        )
        val gap = start.copy(
            text = "明天下午再确认，", side = WeChatChatBackfillVerifier.ChatBubbleSide.AMBIGUOUS,
            msgType = "ambiguous", bounds = intArrayOf(165, 845, 821, 866),
            hasBubbleContainerProof = false, hasCorroboratedConfidence = false, confidence = 0.74f,
        )
        val end = start.copy(text = "共三件。", bounds = intArrayOf(187, 871, 413, 889))
        val row = OcrLineBlock(gap.text, gap.bounds, confidence = gap.confidence,
            secondaryText = gap.text, secondaryConfidence = 0.99f)
        val preview = start.text.replace('，', ',') + gap.text + end.text
        val proof = VerifiedOperatorCommand.digest(preview)
        val frame = WeChatChatBackfillVerifier.ParsedPrivateChatScreen(
            ok = true, items = listOf(start, gap, end), hasUncertainNoticeOrBubble = true,
            uncertainDetail = WeChatChatBackfillVerifier.PrivateChatUncertainDetail.RIGHT_SELF_LOW_CONF,
        )
        fun accepted(f: WeChatChatBackfillVerifier.ParsedPrivateChatScreen = frame, middle: OcrLineBlock = row,
                     digest: String? = proof, text: String = preview) =
            PatrolRecovery.confirmedWrappedReply(f, listOf(OcrLineBlock(start.text, start.bounds), middle,
                OcrLineBlock(end.text, end.bounds)), text, digest)
        assertTrue(accepted())
        assertFalse(accepted(digest = null))
        assertFalse(accepted(digest = VerifiedOperatorCommand.digest(preview + "更多")))
        assertFalse(accepted(middle = row.copy(secondaryText = "不一致")))
        assertFalse(accepted(middle = row.copy(provenBubbleSide = 1)))
        assertFalse(accepted(frame.copy(hasUncertainInboundBoundary = true)))
        assertFalse(accepted(frame.copy(items = listOf(start, gap, end.copy(text = "共五件。")))))
        assertFalse(accepted(frame.copy(items = listOf(start, gap, end.copy(hasBubbleContainerProof = false)))))
        assertFalse(accepted(frame.copy(items = listOf(start, gap, end, gap))))
        val longStart = start.copy(text = "长".repeat(160))
        val longFrame = frame.copy(items = listOf(longStart, gap, end))
        val full = longStart.text + gap.text + end.text
        val digest = VerifiedOperatorCommand.digest(full)
        assertTrue(accepted(longFrame, digest = digest, text = full.take(160)))
        assertFalse(accepted(longFrame, digest = digest, text = "短".repeat(160)))
        assertFalse(accepted(longFrame, digest = VerifiedOperatorCommand.digest(full + "新"), text = full.take(160)))
        assertFalse(accepted(longFrame.copy(items = listOf(longStart, gap, end.copy(text = "共四件。"))),
            digest = digest, text = full.take(160)))
    }

    @Test fun manualSelfReplyAfterServerAnchorCompletesReconcileWithoutLooping() {
        val aiReplyText = "理解您的担心，刚才回复不及时确实影响体验，抱歉。我这边现在可以正常沟通，您有问题直接发我，我会尽快回复并帮您处理；涉及退款、改价或订单变更的，我会及时为您转人工。"
        val aiProof = VerifiedOperatorCommand.digest(aiReplyText)
        val prevCustomer = WeChatChatBackfillVerifier.ParsedChatItem(
            "我想知道你到底靠不靠谱啊", WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND, "text", "",
            intArrayOf(180, 490, 780, 580), hasBubbleContainerProof = true,
        )
        val aiReply = WeChatChatBackfillVerifier.ParsedChatItem(
            aiReplyText, WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF, "text", "",
            intArrayOf(185, 623, 810, 765), hasBubbleContainerProof = true, hasCorroboratedConfidence = false,
        )
        val timeNotice = WeChatChatBackfillVerifier.ParsedChatItem(
            "14:32", WeChatChatBackfillVerifier.ChatBubbleSide.CENTER_SYSTEM, "time", "",
            intArrayOf(460, 815, 540, 824), isSystemNotice = false,
        )
        val manualReply = WeChatChatBackfillVerifier.ParsedChatItem(
            "啊，这是人回的", WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF, "text", "",
            intArrayOf(490, 845, 810, 888), hasBubbleContainerProof = true, hasCorroboratedConfidence = true,
        )
        val frame = WeChatChatBackfillVerifier.ParsedPrivateChatScreen(
            ok = true,
            items = listOf(prevCustomer, aiReply, timeNotice, manualReply),
            hasUncertainNoticeOrBubble = true,
            uncertainDetail = WeChatChatBackfillVerifier.PrivateChatUncertainDetail.RIGHT_SELF_LOW_CONF,
        )
        val blocks = listOf(
            OcrLineBlock(prevCustomer.text, prevCustomer.bounds),
            OcrLineBlock(aiReply.text, aiReply.bounds),
            OcrLineBlock(timeNotice.text, timeNotice.bounds),
            OcrLineBlock(manualReply.text, manualReply.bounds),
        )
        // Human manually typed a RIGHT_SELF reply after server-known AI reply -> MUST pass,
        // even when an older LEFT_INBOUND bubble strictly ABOVE the server anchor had low confidence!
        assertTrue(PatrolRecovery.confirmedAnchoredManualSelfTail(frame, blocks, aiReplyText, aiProof))
        assertTrue(
            PatrolRecovery.confirmedAnchoredManualSelfTail(
                frame.copy(hasLowConfidenceInbound = true),
                blocks,
                aiReplyText,
                aiProof,
            )
        )
        // Also passes when the older multi-line RIGHT_SELF anchor had a clipped 64-char OCR read
        // or was split across RIGHT_SELF + AMBIGUOUS tail line
        val aiTop = aiReply.copy(
            text = aiReplyText.take(64),
            bounds = intArrayOf(185, 623, 810, 717),
            hasBubbleContainerProof = true,
            hasCorroboratedConfidence = false,
        )
        val aiTailAmbig = aiReply.copy(
            text = aiReplyText.drop(64),
            side = WeChatChatBackfillVerifier.ChatBubbleSide.AMBIGUOUS,
            bounds = intArrayOf(185, 725, 620, 765),
            hasBubbleContainerProof = false,
            hasCorroboratedConfidence = false,
            confidence = 0.65f,
        )
        assertTrue(
            PatrolRecovery.confirmedAnchoredManualSelfTail(
                frame.copy(
                    items = listOf(prevCustomer, aiTop, aiTailAmbig, timeNotice, manualReply),
                    hasLowConfidenceInbound = true,
                ),
                blocks,
                aiReplyText,
                aiProof,
            )
        )

        // If an un-ingested customer LEFT_INBOUND message sits between server anchor and manual reply -> MUST fail closed!
        val missedInbound = WeChatChatBackfillVerifier.ParsedChatItem(
            "那帮我查一下订单", WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND, "text", "",
            intArrayOf(180, 780, 580, 825), hasBubbleContainerProof = true, hasCorroboratedConfidence = true,
        )
        assertFalse(
            PatrolRecovery.confirmedAnchoredManualSelfTail(
                frame.copy(items = listOf(prevCustomer, aiReply, missedInbound, manualReply)),
                blocks,
                aiReplyText,
                aiProof,
            )
        )

        // If server anchor was a customer LEFT_INBOUND message and human manually replied directly -> MUST pass!
        val inboundAnchorText = "请问现在有人在吗？"
        val inboundAnchor = prevCustomer.copy(text = inboundAnchorText, bounds = intArrayOf(180, 740, 580, 785))
        assertTrue(
            PatrolRecovery.confirmedAnchoredManualSelfTail(
                frame.copy(items = listOf(inboundAnchor, manualReply), hasUncertainNoticeOrBubble = false),
                listOf(OcrLineBlock(inboundAnchor.text, inboundAnchor.bounds), OcrLineBlock(manualReply.text, manualReply.bounds)),
                inboundAnchorText,
                VerifiedOperatorCommand.digest(inboundAnchorText),
            )
        )

        // If server anchor is NOT visible on screen -> MUST fail closed!
        assertFalse(
            PatrolRecovery.confirmedAnchoredManualSelfTail(
                frame.copy(items = listOf(prevCustomer, manualReply), hasUncertainNoticeOrBubble = false),
                blocks,
                aiReplyText,
                aiProof,
            )
        )

        // Tracker enforces exponential backoff and hard cap (never infinite-loops every 2m forever!)
        val tracker = ManagedContactReconcileTracker()
        tracker.syncEpoch("s", 2, "epoch_cap", true)
        val ids = listOf("quukk2026")
        repeat(3) { tracker.recordAttempt("quukk2026", 10_000L + it * 15_000L) }
        assertNull(tracker.nextPendingContactId(ids, 159_999L))
        assertEquals("quukk2026", tracker.nextPendingContactId(ids, 160_000L))
        tracker.recordAttempt("quukk2026", 160_000L) // 4th attempt -> 5m cooldown
        assertNull(tracker.nextPendingContactId(ids, 459_999L))
        assertEquals("quukk2026", tracker.nextPendingContactId(ids, 460_000L))
        tracker.recordAttempt("quukk2026", 460_000L) // 5th attempt -> 15m cooldown
        assertNull(tracker.nextPendingContactId(ids, 1_359_999L))
        assertEquals("quukk2026", tracker.nextPendingContactId(ids, 1_360_000L))
        tracker.recordAttempt("quukk2026", 1_360_000L) // 6th attempt -> hard cap reached for this epoch
        assertNull(tracker.nextPendingContactId(ids, 9_999_999L))
    }

    @Test
    fun patrolMediaDedupBlocksSameScreenAndTailOnlySynthesisWhileAllowingNewNotifOrChangedScreen() {
        val left = WeChatChatBackfillVerifier.ParsedChatItem(
            text = "[视频]",
            side = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND,
            msgType = "non_text",
            sectionTimeHint = "",
            bounds = intArrayOf(160, 500, 420, 760),
            isSystemNotice = false,
        )
        val blocksA = listOf(
            OcrLineBlock("酷客", intArrayOf(440, 60, 560, 92)),
            OcrLineBlock("11:26", intArrayOf(450, 420, 550, 445)),
            OcrLineBlock("00:05", intArrayOf(310, 710, 390, 735), provenBubbleSide = 1),
        )
        val blocksBClockTick = listOf(
            OcrLineBlock("酷客", intArrayOf(440, 60, 560, 92)),
            OcrLineBlock("11:52", intArrayOf(450, 420, 550, 445)),
            OcrLineBlock("00:05", intArrayOf(310, 710, 390, 735), provenBubbleSide = 1),
        )
        val digestA = PatrolMediaDedup.screenContentDigest(listOf(left), blocksA)
        val digestB = PatrolMediaDedup.screenContentDigest(listOf(left), blocksBClockTick)
        assertEquals(digestA, digestB)

        val hint = "[视频号] 测试视频摘要"
        // 1. Tail-mismatch patrol without red badge / clock advance / notification must NOT synthesize media message.
        val homeKey = PatrolMediaDedup.mediaTriggerKey(
            hint, hasFreshNotif = false, notifPostMs = 0L,
            homeTriggerAtMs = 1700000000100L, homeUnreadCount = 1, screenDigest = digestA,
        )
        assertFalse(
            PatrolMediaDedup.shouldSynthesizeRichMedia(
                richMediaHint = hint,
                hasFreshNotif = false,
                notifPostMs = 0L,
                hasUnreadHomeEvidence = false,
                homeTriggerAtMs = 0L,
                triggerKey = homeKey,
                lastTriggerKey = null,
            )
        )

        // 2. Real HomeList unread evidence on unseen event succeeds once with deterministic event nonce.
        assertTrue(
            PatrolMediaDedup.shouldSynthesizeRichMedia(
                richMediaHint = hint,
                hasFreshNotif = false,
                notifPostMs = 0L,
                hasUnreadHomeEvidence = true,
                homeTriggerAtMs = 1700000000100L,
                triggerKey = homeKey,
                lastTriggerKey = null,
            )
        )
        val nonce1 = PatrolMediaDedup.mediaDedupeNonce(false, 0L, 1700000000100L, 1, digestA)
        val nonce2 = PatrolMediaDedup.mediaDedupeNonce(false, 0L, 1700000000100L, 1, digestB)
        assertEquals(nonce1, nonce2)

        // 3. Re-scanning the exact same home event (even after clock ticks) MUST block repeat synthesis.
        assertFalse(
            PatrolMediaDedup.shouldSynthesizeRichMedia(
                richMediaHint = hint,
                hasFreshNotif = false,
                notifPostMs = 0L,
                hasUnreadHomeEvidence = true,
                homeTriggerAtMs = 1700000000100L,
                triggerKey = homeKey,
                lastTriggerKey = homeKey,
            )
        )

        // 3b. A distinct new HomeList unread event (new badge / timestamp) with identical OCR screen digest IS allowed once with distinct nonce.
        val homeKey2 = PatrolMediaDedup.mediaTriggerKey(
            hint, hasFreshNotif = false, notifPostMs = 0L,
            homeTriggerAtMs = 1700000005500L, homeUnreadCount = 1, screenDigest = digestB,
        )
        assertNotEquals(homeKey, homeKey2)
        val nonce3 = PatrolMediaDedup.mediaDedupeNonce(false, 0L, 1700000005500L, 1, digestB)
        assertNotEquals(nonce1, nonce3)
        assertTrue(
            PatrolMediaDedup.shouldSynthesizeRichMedia(
                richMediaHint = hint,
                hasFreshNotif = false,
                notifPostMs = 0L,
                hasUnreadHomeEvidence = true,
                homeTriggerAtMs = 1700000005500L,
                triggerKey = homeKey2,
                lastTriggerKey = homeKey,
            )
        )

        // 4. A genuinely new notification timestamp with the same summary text IS allowed once.
        val notifKey = PatrolMediaDedup.mediaTriggerKey(
            hint, hasFreshNotif = true, notifPostMs = 1700000001000L,
            homeTriggerAtMs = 0L, homeUnreadCount = 0, screenDigest = digestA,
        )
        assertTrue(
            PatrolMediaDedup.shouldSynthesizeRichMedia(
                richMediaHint = hint,
                hasFreshNotif = true,
                notifPostMs = 1700000001000L,
                hasUnreadHomeEvidence = false,
                homeTriggerAtMs = 0L,
                triggerKey = notifKey,
                lastTriggerKey = homeKey2,
            )
        )
        assertFalse(
            PatrolMediaDedup.shouldSynthesizeRichMedia(
                richMediaHint = hint,
                hasFreshNotif = true,
                notifPostMs = 1700000001000L,
                hasUnreadHomeEvidence = false,
                homeTriggerAtMs = 0L,
                triggerKey = notifKey,
                lastTriggerKey = notifKey,
            )
        )
    }

    @Test fun syntheticMediaTailRequiresExactServerCardDigestsAndNothingBelow() {
        val left = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
        val right = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
        val ambiguous = WeChatChatBackfillVerifier.ChatBubbleSide.AMBIGUOUS
        val summary = "客户发来消息：[视频号] 测试博主视频"
        val summaryProof = VerifiedOperatorCommand.digest(summary)
        val selfText = "您刚发来的消息已收到～稍后为您确认"
        val selfProof = VerifiedOperatorCommand.digest("您刚发来的消息已收到~稍后为您确认")
        val selfItem = WeChatChatBackfillVerifier.ParsedChatItem(
            selfText, right, "text", "", intArrayOf(220, 200, 830, 320),
            hasBubbleContainerProof = true, hasCorroboratedConfidence = true,
        )
        val b1 = WeChatChatBackfillVerifier.ParsedChatItem(
            "视频卡片标题第一行测试", left, "text", "", intArrayOf(180, 520, 660, 580),
            hasBubbleContainerProof = true, hasCorroboratedConfidence = true,
        )
        val b2 = WeChatChatBackfillVerifier.ParsedChatItem(
            "视频卡片正文描述第二行测试内容", left, "text", "", intArrayOf(180, 610, 680, 790),
            hasBubbleContainerProof = true, hasCorroboratedConfidence = false,
        )
        val b3 = WeChatChatBackfillVerifier.ParsedChatItem(
            "w 测试博主", left, "text", "", intArrayOf(180, 810, 420, 855),
            hasBubbleContainerProof = false, hasCorroboratedConfidence = false,
        )
        fun seqDigest(vararg texts: String): String =
            VerifiedOperatorCommand.digest(
                texts.joinToString("") { VerifiedOperatorCommand.digest(PatrolRecovery.canonicalMediaText(it)) }
            )

        val b1Variant = b1.copy(text = "视频卡片标题第一行测式")
        val seqProofs = setOf(
            seqDigest(b1.text, b2.text, b3.text),
            seqDigest(b1Variant.text, b2.text, b3.text),
        )
        val items = listOf(selfItem, b1, b2, b3)
        val cardMedia = HistoryMediaBoundaryObservation(
            HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, 1, 1080, 2376, intArrayOf(), intArrayOf(),
            intArrayOf(), intArrayOf(170, 380, 680, 860), true, 30, intArrayOf(), intArrayOf(),
            hasUnexplainedContentBelowMedia = false, hasInputBarStructure = true, coveredSelfTopNorm = null,
        )
        val blocks = items.mapIndexed { idx, it ->
            OcrLineBlock(
                it.text, it.bounds,
                historyMediaBoundaryObservation = if (idx == 0) cardMedia else null,
            )
        }
        val parsed = WeChatChatBackfillVerifier.ParsedPrivateChatScreen(
            ok = true, items = items, hasLowConfidenceInbound = true, hasUncertainNoticeOrBubble = true,
        )
        fun check(
            f: WeChatChatBackfillVerifier.ParsedPrivateChatScreen = parsed,
            bl: List<OcrLineBlock> = blocks,
            sTail: String = summary,
            sProof: String? = summaryProof,
            sProofs: Set<String> = seqProofs,
            rProof: String? = selfProof,
            tDigest: String? = summaryProof,
        ) = PatrolRecovery.confirmedSyntheticMediaTail(f, bl, sTail, sProof, sProofs, rProof, tDigest)

        assertTrue(check())
        // Verified 1-line OCR drift variant sequence also matches.
        assertTrue(check(f = parsed.copy(items = listOf(selfItem, b1Variant, b2, b3))))
        // Resent identical multi-line card after the self anchor scrolled offscreen MUST fail closed.
        assertFalse(check(f = parsed.copy(items = listOf(b1, b2, b3))))
        assertFalse(check(rProof = null))
        assertFalse(check(f = parsed.copy(items = listOf(selfItem.copy(text = "另一条回复"), b1, b2, b3))))
        assertFalse(check(f = parsed.copy(items = listOf(selfItem.copy(hasBubbleContainerProof = false), b1, b2, b3))))
        // Pure timestamp divider after the self anchor is allowed, while recall or new-message notices MUST fail closed.
        val center = WeChatChatBackfillVerifier.ChatBubbleSide.CENTER_SYSTEM
        val timeDivider = WeChatChatBackfillVerifier.ParsedChatItem(
            "11:18", center, "text", "", intArrayOf(440, 340, 560, 370),
            hasBubbleContainerProof = false, hasCorroboratedConfidence = true, isSystemNotice = true,
        )
        assertTrue(check(f = parsed.copy(items = listOf(selfItem, timeDivider, b1, b2, b3))))
        assertTrue(check(f = parsed.copy(items = listOf(selfItem, timeDivider.copy(text = "昨天"), b1, b2, b3))))
        assertTrue(check(f = parsed.copy(items = listOf(selfItem, timeDivider.copy(text = "12月22日"), b1, b2, b3))))
        val recallNotice = timeDivider.copy(text = "对方撤回了一条消息")
        assertFalse(check(f = parsed.copy(items = listOf(selfItem, recallNotice, b1, b2, b3))))
        val newMsgDivider = timeDivider.copy(text = "以下为新消息")
        assertFalse(check(f = parsed.copy(items = listOf(selfItem, newMsgDivider, b1, b2, b3))))
        // Appended duplicate, inline duplicate, reordered, and truncated sequences MUST all fail closed.
        val dupTail = b1.copy(bounds = intArrayOf(180, 860, 660, 892))
        assertFalse(check(f = parsed.copy(items = listOf(selfItem, b1, b2, b3, dupTail))))
        assertFalse(check(f = parsed.copy(items = listOf(selfItem, b1, b1.copy(bounds = intArrayOf(180, 585, 660, 605)), b2, b3))))
        assertFalse(check(f = parsed.copy(items = listOf(selfItem, b1, b3.copy(bounds = intArrayOf(180, 610, 420, 655)), b2.copy(bounds = intArrayOf(180, 680, 680, 855))))))
        assertFalse(check(f = parsed.copy(items = listOf(selfItem, b1, b2.copy(bounds = intArrayOf(180, 680, 680, 855))))))
        // Long (>160 code points) synthetic summary preview binds to the full-tail server digest.
        val longFullSummary = "客户发来消息：[视频号] " + "测".repeat(175)
        val longPreview = longFullSummary.take(160)
        val longProof = VerifiedOperatorCommand.digest(longFullSummary)
        assertTrue(check(sTail = longPreview, sProof = longProof, tDigest = longProof))
        assertFalse(check(sTail = longPreview, sProof = longProof, tDigest = null))
        assertFalse(check(sTail = longPreview, sProof = longProof, tDigest = longProof.reversed()))
        assertFalse(check(sTail = "客户发来消息：[视频号] 短摘要不匹配", sProof = longProof, tDigest = longProof))
        // Tolerates one left-gutter avatar tile alongside the verified card.
        val avatar = WeChatChatBackfillVerifier.ParsedChatItem(
            "图", ambiguous, "text", "", intArrayOf(30, 520, 125, 575),
            hasBubbleContainerProof = false, hasCorroboratedConfidence = false,
        )
        assertTrue(check(f = parsed.copy(items = listOf(selfItem, avatar, b1, b2, b3))))

        // Rejects non-synthetic tail, wrong digest, missing proofs, or group chats.
        assertFalse(check(sTail = "普通文本消息", sProof = VerifiedOperatorCommand.digest("普通文本消息")))
        assertFalse(check(sProof = summaryProof.reversed()))
        assertFalse(check(sProofs = emptySet()))
        assertFalse(check(f = parsed.copy(isGroupDetected = true)))

        // Rejects ANY new/unverified inbound message below or above the card.
        val newMsg = WeChatChatBackfillVerifier.ParsedChatItem(
            "请问发货了吗", left, "text", "", intArrayOf(180, 862, 460, 892),
            hasBubbleContainerProof = true, hasCorroboratedConfidence = true,
        )
        assertFalse(check(f = parsed.copy(items = items + newMsg)))
        assertFalse(check(bl = blocks + OcrLineBlock("请问发货了吗", intArrayOf(180, 862, 460, 892))))

        // Rejects an AMBIGUOUS item inside the chat message column.
        val midAmb = avatar.copy(bounds = intArrayOf(200, 800, 420, 845))
        assertFalse(check(f = parsed.copy(items = listOf(selfItem, b1, b2, midAmb, b3))))

        // Multi-line RIGHT_SELF anchor split across contiguous boxed items reconstructs the full self digest.
        val selfPart1 = selfItem.copy(text = "您刚发来的消息已收到～", bounds = intArrayOf(220, 200, 830, 250))
        val selfPart2 = selfItem.copy(text = "稍后为您确认", bounds = intArrayOf(220, 260, 620, 310))
        assertTrue(check(f = parsed.copy(items = listOf(selfPart1, selfPart2, b1, b2, b3))))
        // Non-contiguous or unboxed preceding self fragment must NOT join to satisfy the self anchor.
        assertFalse(check(f = parsed.copy(items = listOf(selfPart1.copy(bounds = intArrayOf(220, 140, 830, 190)), selfPart2, b1, b2, b3))))
        assertFalse(check(f = parsed.copy(items = listOf(selfPart1.copy(hasBubbleContainerProof = false), selfPart2, b1, b2, b3))))

        // Whitespace and fullwidth/halfwidth punctuation OCR variance on self anchor or card lines matches canonically.
        val spacedSelf = selfItem.copy(text = "您刚发来的消息已收到 ~ 稍后为您确认")
        val spacedB3 = b3.copy(text = "w测试博主")
        assertTrue(check(f = parsed.copy(items = listOf(spacedSelf, b1, b2, spacedB3))))

        // Boxed card containers flush against pixel-measured input bar (mStat=NONE, neutral pixel gap verified, gap<=35, all boxed) pass,
        // while any non-neutral gap, wide gap, missing input bar, or unboxed line rejects.
        val flushB3 = b3.copy(bounds = intArrayOf(180, 845, 420, 890), hasBubbleContainerProof = true)
        val flushItems = listOf(selfItem, b1, b2, flushB3)
        val noneFlushMedia = HistoryMediaBoundaryObservation(
            HistoryMediaBoundaryStatus.NONE, 0, 1080, 2376, intArrayOf(), intArrayOf(),
            intArrayOf(), intArrayOf(), true, 16, intArrayOf(), intArrayOf(),
            hasUnexplainedContentBelowMedia = false, hasInputBarStructure = true,
            inputBarTopPx = (2376 * 910) / 1000, coveredSelfTopNorm = null,
        )
        val flushBlocks = flushItems.mapIndexed { idx, it ->
            OcrLineBlock(it.text, it.bounds, historyMediaBoundaryObservation = if (idx == 0) noneFlushMedia else null)
        }
        assertTrue(check(f = parsed.copy(items = flushItems), bl = flushBlocks))
        val nonNeutralFlush = noneFlushMedia.copy(hasNeutralBottomWhitespace = false)
        assertFalse(check(
            f = parsed.copy(items = flushItems),
            bl = listOf(flushBlocks.first().copy(historyMediaBoundaryObservation = nonNeutralFlush)) + flushBlocks.drop(1),
        ))
        assertFalse(check(
            f = parsed.copy(items = listOf(selfItem, b1, b2, flushB3.copy(hasBubbleContainerProof = false))),
            bl = flushBlocks,
        ))
        val wideGapMedia = noneFlushMedia.copy(inputBarTopPx = (2376 * 960) / 1000)
        assertFalse(check(
            f = parsed.copy(items = flushItems),
            bl = listOf(flushBlocks.first().copy(historyMediaBoundaryObservation = wideGapMedia)) + flushBlocks.drop(1),
        ))

        // Rejects missing/NONE non-flush media coverage, non-neutral bottom whitespace, unexplained pixels, missing input bar, lower media, or duplicate candidates.
        val noMediaBlocks = items.map { OcrLineBlock(it.text, it.bounds) }
        assertFalse(check(bl = noMediaBlocks))
        val noneMedia = cardMedia.copy(status = HistoryMediaBoundaryStatus.NONE)
        assertFalse(check(bl = listOf(blocks.first().copy(historyMediaBoundaryObservation = noneMedia)) + blocks.drop(1)))
        val nonNeutralMedia = cardMedia.copy(hasNeutralBottomWhitespace = false)
        assertFalse(check(bl = listOf(blocks.first().copy(historyMediaBoundaryObservation = nonNeutralMedia)) + blocks.drop(1)))
        val unexplainedMedia = cardMedia.copy(hasUnexplainedContentBelowMedia = true)
        assertFalse(check(bl = listOf(blocks.first().copy(historyMediaBoundaryObservation = unexplainedMedia)) + blocks.drop(1)))
        val noInputBarMedia = cardMedia.copy(hasInputBarStructure = false)
        assertFalse(check(bl = listOf(blocks.first().copy(historyMediaBoundaryObservation = noInputBarMedia)) + blocks.drop(1)))
        val lowerMedia = cardMedia.copy(mediaBoundsNorm = intArrayOf(170, 380, 680, 890))
        assertFalse(check(bl = listOf(blocks.first().copy(historyMediaBoundaryObservation = lowerMedia)) + blocks.drop(1)))
        val dupMedia = cardMedia.copy(status = HistoryMediaBoundaryStatus.DUPLICATE_OR_AMBIGUOUS, candidateCount = 2)
        assertFalse(check(bl = listOf(blocks.first().copy(historyMediaBoundaryObservation = dupMedia)) + blocks.drop(1)))

        // Rejects card shifted above the terminal viewport band (e.g. pushed up by an unseen message).
        val shifted = b3.copy(bounds = intArrayOf(180, 690, 420, 740))
        assertFalse(check(f = parsed.copy(items = listOf(selfItem, b1, b2, shifted))))

        // Single-bubble match requires positive media coverage + corroborated container + matching preceding self proof.
        val singleItem = b1.copy(bounds = intArrayOf(180, 810, 660, 860))
        val singleBlocks = listOf(
            OcrLineBlock(selfItem.text, selfItem.bounds, historyMediaBoundaryObservation = cardMedia),
            OcrLineBlock(singleItem.text, singleItem.bounds),
        )
        val singleSeqProofs = setOf(seqDigest(singleItem.text))
        assertTrue(check(f = parsed.copy(items = listOf(selfItem, singleItem)), bl = singleBlocks, sProofs = singleSeqProofs))
        assertFalse(check(
            f = parsed.copy(items = listOf(selfItem.copy(text = "另一条回复"), singleItem)),
            bl = singleBlocks,
            sProofs = singleSeqProofs,
        ))

        // Wide green self-bubble split as RIGHT_SELF + AMBIGUOUS/CENTER_SYSTEM + RIGHT_SELF (R+X+R) reconstructs self anchor,
        // and Channels edge proof matches when middle thumbnail OCR drifts by a character while head+count+creator footer match.
        val wideSelf1 = selfItem.copy(
            side = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF,
            text = "您刚连发的几条消息都收到啦～",
            bounds = intArrayOf(155, 455, 850, 505),
            hasBubbleContainerProof = true,
            hasCorroboratedConfidence = true,
        )
        val wideSelf2 = selfItem.copy(
            side = WeChatChatBackfillVerifier.ChatBubbleSide.CENTER_SYSTEM,
            text = "如需了解部署配置或",
            bounds = intArrayOf(155, 507, 853, 555),
            hasBubbleContainerProof = true,
            hasCorroboratedConfidence = true,
        )
        val wideSelf3 = selfItem.copy(
            side = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF,
            text = "直接告诉我即可哦。",
            bounds = intArrayOf(155, 557, 680, 595),
            hasBubbleContainerProof = true,
            hasCorroboratedConfidence = true,
        )
        val wideSelfProof = VerifiedOperatorCommand.digest(
            PatrolRecovery.canonicalMediaText(wideSelf1.text + wideSelf2.text + wideSelf3.text),
        )
        val cardHead = b1.copy(bounds = intArrayOf(160, 675, 520, 710))
        val cardBodyDrifted = b2.copy(text = "视频卡片正文描述第二行测式内容", bounds = intArrayOf(160, 715, 525, 868))
        val cardFoot = b3.copy(text = "测试博主", bounds = intArrayOf(165, 872, 340, 890), hasBubbleContainerProof = true)
        val edgeItems = listOf(wideSelf1, wideSelf2, wideSelf3, cardHead, cardBodyDrifted, cardFoot)
        val edgeBlocks = edgeItems.mapIndexed { idx, it ->
            OcrLineBlock(it.text, it.bounds, historyMediaBoundaryObservation = if (idx == 0) noneFlushMedia else null)
        }
        val edgeProofs = setOf(PatrolRecovery.channelsEdgesDigest(cardHead.text, 3, cardFoot.text))
        assertTrue(
            PatrolRecovery.confirmedSyntheticMediaTail(
                parsed = parsed.copy(items = edgeItems),
                blocks = edgeBlocks,
                serverTail = summary,
                mediaSummaryProof = summaryProof,
                mediaSeqProofs = seqProofs,
                mediaSelfProof = wideSelfProof,
                mediaChannelsEdgeProofs = edgeProofs,
            ),
        )
        // Rejects Channels edge proof if a new bubble is appended or prepended (count mismatch) or outside card column/span.
        val extraAfter = cardFoot.copy(text = "新消息", bounds = intArrayOf(165, 875, 340, 892))
        assertFalse(
            PatrolRecovery.confirmedSyntheticMediaTail(
                parsed = parsed.copy(items = listOf(wideSelf1, wideSelf2, wideSelf3, cardHead, cardBodyDrifted, cardFoot, extraAfter)),
                blocks = edgeBlocks + OcrLineBlock(extraAfter.text, extraAfter.bounds),
                serverTail = summary,
                mediaSummaryProof = summaryProof,
                mediaSeqProofs = seqProofs,
                mediaSelfProof = wideSelfProof,
                mediaChannelsEdgeProofs = edgeProofs,
            ),
        )
        val wideSpanHead = cardHead.copy(bounds = intArrayOf(160, 580, 520, 610))
        assertFalse(
            PatrolRecovery.confirmedSyntheticMediaTail(
                parsed = parsed.copy(items = listOf(wideSelf1, wideSelf2, wideSelf3, wideSpanHead, cardBodyDrifted, cardFoot)),
                blocks = edgeBlocks,
                serverTail = summary,
                mediaSummaryProof = summaryProof,
                mediaSeqProofs = seqProofs,
                mediaSelfProof = wideSelfProof,
                mediaChannelsEdgeProofs = edgeProofs,
            ),
        )
        // Rejects unboxed or time-divider middle line in self anchor stitching.
        assertFalse(
            PatrolRecovery.confirmedSyntheticMediaTail(
                parsed = parsed.copy(items = listOf(wideSelf1, wideSelf2.copy(hasBubbleContainerProof = false), wideSelf3, cardHead, cardBodyDrifted, cardFoot)),
                blocks = edgeBlocks,
                serverTail = summary,
                mediaSummaryProof = summaryProof,
                mediaSeqProofs = seqProofs,
                mediaSelfProof = wideSelfProof,
                mediaChannelsEdgeProofs = edgeProofs,
            ),
        )
    }
}
