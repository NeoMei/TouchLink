package com.touchlink.android.wechat

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

class TrialPolicyTest {
    private val now = 3_000_000L
    private val p = TrialPolicy("sub\ndevice\nwx\n3\n小明".trialDigest(), "小明", "Demo 群", 3, "小李", "朋友圈测试 1010", 1_000_000L)
    private val msg = WeChatNotificationSignal("com.tencent.mm", true, true, 0,
        title = "Demo 群", fullText = "[2条]小李: @小明\u2005你好", postTimeMs = now, sourceMsgId = "notification")
    private fun line(s: String, x: Int, y: Int, side: Int = 0, width: Int = 60) =
        OcrLineBlock(s, intArrayOf(x, y-8, x+width, y+8), provenBubbleSide = side)

    @Test fun deviceAccountAndGenerationAreAllRequired() {
        val ok = WeChatManagedProfileState(true, deviceId="device", subscriptionId="sub",
            bindingVersion=3, cloneSlot="primary", wechatId="wx", wechatAccountName="小明")
        assertTrue(p.bound(ok))
        for (wrong in listOf(ok.copy(active=false), ok.copy(deviceId="another"), ok.copy(subscriptionId="sub2"),
            ok.copy(bindingVersion=4), ok.copy(cloneSlot="clone"), ok.copy(wechatId="other"), ok.copy(wechatAccountName="小张")))
            assertFalse(p.bound(wrong))
    }

    @Test fun onlyFreshPrimaryExactNotifications() {
        for (s in listOf(msg.copy(title="Demo 群友"), msg.copy(title="Demo群"), msg.copy(androidUserId=999),
            msg.copy(matchesPrimaryUserHandle=false), msg.copy(fromNotificationListener=false), msg.copy(sourceMsgId=""),
            msg.copy(pkg="com.other"), msg.copy(postTimeMs=now+1), msg.copy(postTimeMs=now-45_001),
            msg.copy(fullText="小明: @小明"), msg.copy(fullText="无发送者"))) assertNull(p.notice(s, now))
        assertNull(p.notice(msg.copy(postTimeMs=p.after), p.after))
        assertTrue(p.notice(msg, now)!!.mention)
        assertTrue(p.notice(msg.copy(isGroupConversation=true), now)!!.mention)
    }

    @Test fun ordinaryAndSimilarNamesRemainReadOnly() {
        for (text in listOf("有人@我","@小明同学 你好","您好","abc@小明","@小明2"))
            assertFalse(p.notice(msg.copy(fullText="小李: $text"), now)!!.mention)
        for (text in listOf("@小明", "＠小明，收到", "测试 @小明 好"))
            assertTrue(p.notice(msg.copy(fullText="小李: $text"), now)!!.mention)
    }

    @Test fun headerNeedsNameAndMemberCountAndNoCompetingRow() {
        val row = line("Demo 群",190,155)
        assertEquals(row,p.row(listOf(row)))
        assertNull(p.row(listOf(row,row)))
        assertNull(p.row(listOf(line("Demo群助手",190,155))))
        for (name in listOf("Demo群", "Demo群(4)", "Demo群友(3)", "Demo群（3）(3)"))
            assertFalse(p.isGroup(listOf(line(name,385,80,width=230))))
        assertTrue(p.isGroup(listOf(line("Demo群（3）",385,80,width=230))))
    }

    @Test fun currentLeftBubbleMustMatchBothNotificationAndSender() {
        val n = p.notice(msg,now)!!
        val title = line("Demo 群（3）",385,80,width=230)
        val sender = line("小李",160,280)
        val body = line("@小明 你好",188,319,1)
        val ok = listOf(title,sender,body)
        assertTrue(p.matches(ok,n))
        assertFalse(p.matches(ok,n.copy(mention=false)))
        assertFalse(p.matches(ok,n.copy(sender="小张")))
        assertFalse(p.matches(ok,n.copy(body="@小明 你好2")))
        assertFalse(p.matches(ok + line("新消息",188,450,1),n))
        assertFalse(p.matches(listOf(title,sender,body.copy(provenBubbleSide=2)),n))
        assertFalse(p.matches(ok.drop(1),n))
    }

    @Test fun momentRequiresSingleNewMarkerAndMatchingAuthor() {
        val who = line("小李",170,446)
        val test = line("朋友圈测试9876",170,480)
        val marker = test.copy(text=p.marker)
        val time = line("2分钟前",170,535)
        val good = listOf(who,marker,time)
        assertSame(time,p.moment(good,now))
        assertNull(p.moment(good,p.after+175_000))
        assertNull(p.moment(good + marker, now))
        assertNull(p.moment(good + line("另一段",170,510), now))
        assertNull(p.moment(listOf(who,test,time), now))
        assertNull(p.moment(listOf(who.copy(text="小李同学"),marker,time), now))
        assertNull(p.moment(listOf(who,marker,time.copy(text="昨天")), now))
    }

    @Test fun detailNeedsAnExplicitSameDayPinAndTheWholePost() {
        val stamp = java.time.LocalDateTime.of(2027, 1, 5, 9, 45)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val scope = p.copy(after = stamp - 60_000, detailAt = stamp, detailSignature = "a".repeat(64))
        val good = listOf(line("详情",450,79), line(scope.author,156,135),
            line(scope.marker,156,165), line("09:45",153,199))
        val checked = stamp + 180_000
        assertTrue(scope.pinnedDetail(good,checked))
        assertFalse(p.pinnedDetail(good,checked))
        assertFalse(scope.copy(detailSignature="").pinnedDetail(good,checked))
        assertFalse(scope.copy(after=stamp).pinnedDetail(good,checked))
        assertFalse(scope.pinnedDetail(good,stamp - 1))
        assertFalse(scope.pinnedDetail(good,stamp + 16 * 3_600_000L))
        assertFalse(scope.pinnedDetail(good,stamp + 86_400_000L))
        for (i in good.indices) {
            assertFalse(scope.pinnedDetail(good.minus(good[i]), checked))
            assertFalse(scope.pinnedDetail(good + good[i], checked))
        }
        assertFalse(scope.pinnedDetail(good + line("已有评论",180,308), checked))
        assertFalse(scope.copy(marker="朋友圈测试 1011").pinnedDetail(good,checked))
        assertFalse(scope.copy(author="小李同学").pinnedDetail(good,checked))
        assertFalse(scope.copy(detailAt=stamp+60_000).pinnedDetail(good,checked))
    }

    @Test fun detailRasterNeedsEveryPixelAndItsBoundScopeEvenWhenTextLooksRight() {
        val stamp = java.time.LocalDateTime.of(2027, 1, 5, 9, 45)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val base = p.copy(after = stamp - 60_000, detailAt = stamp, detailSignature = "a".repeat(64))
        val pixels = IntArray(2 * 355) { it }
        val digest = base.rasterDigest(2, 1000, pixels)
        val scope = base.copy(detailRaster = digest)
        val lines = listOf(line("详情",450,79), line(scope.author,156,135),
            line(scope.marker,156,165), line("09:45",153,199))
        assertFalse(scope.pinnedDetail(lines, stamp))
        assertTrue(scope.pinnedDetail(lines, stamp, digest))
        assertTrue(scope.pinnedDetail(lines.dropLast(1) + line("09:4S",153,199), stamp, digest))
        assertFalse(scope.pinnedDetail(lines + line("已有评论",180,310), stamp, digest))
        assertFalse(scope.pinnedDetail(lines, stamp + 86_400_000, digest))
        for (other in listOf(scope.copy(author="另一人"), scope.copy(marker="测试 4321"),
                scope.copy(binding="b".repeat(64)), scope.copy(detailAt=stamp - 1))) {
            assertFalse(other.pinnedDetail(lines, stamp, other.rasterDigest(2, 1000, pixels)))
        }
        pixels[0] = pixels[0] xor 1
        assertFalse(scope.pinnedDetail(lines, stamp, scope.rasterDigest(2, 1000, pixels)))
    }

    @Test fun detailReceiptRequiresThisPostAndOneAlignedAuthorTimeAndBody() {
        val at = java.time.LocalDateTime.of(2027, 1, 5, 9, 45, 59)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val text = "收到，测试"
        val good = listOf(line(p.author,156,135), line(p.marker,155,166),
            line(p.alias,249,254), line("09:45",849,253), line(text,248,283))
        fun visible(lines: Lines) = p.detailCommentVisible(lines, text, at, at + 2000)
        assertTrue(visible(good))
        assertTrue(visible(good.take(3) + line("09：46",849,253) + line("收到,测试",248,283)))
        assertFalse(p.detailCommentVisible(good, text, at, at + 33_000))
        assertFalse(p.detailCommentVisible(good, text, at, at - 1))
        for (item in good) {
            assertFalse(visible(good - item))
            assertFalse(visible(good + item))
            assertFalse(visible(good - item + item.copy(text = item.text + "1")))
        }
        assertFalse(visible(good.take(3) + line("09:44",849,253) + good.last()))
        for (bad in listOf(line(text,248,944), line(text,349,283), line(text,248,310)))
            assertFalse(visible(good.dropLast(1) + bad))
    }

    @Test fun editorPinCannotStandAloneOrAcceptChangedPixels() {
        val pixels = IntArray(2 * 77) { it }
        val digest = p.rasterDigest(2, 1000, pixels, editor = true)
        assertFalse(p.verifiedEmptyEditor(""))
        assertFalse(p.copy(emptyEditorRaster = digest).verifiedEmptyEditor(digest))
        val scope = p.copy(detailRaster = "a".repeat(64), emptyEditorRaster = digest)
        assertTrue(scope.verifiedEmptyEditor(digest))
        pixels[pixels.lastIndex]++
        assertFalse(scope.verifiedEmptyEditor(p.rasterDigest(2, 1000, pixels, editor = true)))
    }

    @Test fun exactEditorRequiresTextPixelsAndGreenBoundsInEachCursorPhase() {
        val a = IntArray(100 * 52)
        for (y in 8..44) for (x in 83..97) a[y * 100 + x] = 0xff07c160.toInt()
        val b = a.copyOf().also { it[48]++ }
        val base = p.copy(detailRaster="a".repeat(64), emptyEditorRaster="b".repeat(64))
        fun digest(data: IntArray) = base.filledDigest(100, 1000, data, "测试")
        val scope = base.copy(filledEditorRasters = setOf(digest(a), digest(b)))
        assertEquals(900 to 582, scope.filledButton(100, 1000, a, "测试"))
        assertEquals(900 to 582, scope.filledButton(100, 1000, b, "测试"))
        assertNull(scope.filledButton(100, 1000, a, "其他"))
        assertNull(base.filledButton(100, 1000, a, "测试"))
        a[50]++
        assertNull(scope.filledButton(100, 1000, a, "测试"))
        a.fill(0)
        assertNull(base.copy(filledEditorRasters=setOf(digest(a))).filledButton(100, 1000, a, "测试"))
    }

    @Test fun firstDiscoverEntryMustBeAnExactAndUniqueLabel() {
        val label = line("朋友圈",137,139,width=131)
        assertSame(label, p.entry(listOf(label)))
        assertNull(p.entry(listOf(label,label)))
        assertNull(p.entry(listOf(label.copy(text="朋友圈消息"))))
        assertNull(p.entry(listOf(label.copy(provenBubbleSide=1))))
        assertNull(p.entry(listOf(line("朋友圈",137,320,width=131))))
        assertNull(p.entry(listOf(line("朋友圈",665,140,width=131))))
    }

    @Test fun noLikeOrUnrelatedSend() {
        val like = line("赞",470,585)
        val comment = line("评论",703,585)
        assertSame(comment,p.menu(listOf(like,comment),587))
        assertNull(p.menu(listOf(like),587))
        assertNull(p.menu(listOf(like,comment),650))
        val edit = line("测试文字",152,942)
        val send = line("发送",866,943)
        assertSame(send,p.send(listOf(edit,send),"测试文字"))
        assertNull(p.send(listOf(edit,send),"测试"))
        assertNull(p.send(listOf(edit,send,send),"测试文字"))
    }

    @Test fun timeoutCanStillCleanUpAnOwnedDraftButNeverAfterDispatch() = runBlocking {
        var cleared = 0
        val child = launch {
            try {
                cancel()
                yield()
            } finally {
                cleanupTrialDraft(true, false) {
                    yield()
                    cleared++
                    true
                }
            }
        }
        child.join()
        assertEquals(1, cleared)
        assertNull(cleanupTrialDraft(false, false) { error("not ours") })
        assertNull(cleanupTrialDraft(true, true) { error("send already attempted") })
        assertEquals(false, cleanupTrialDraft(true, false) { false })
    }

    @Test fun groupNoticeSupportsMentionPrefixAndMultilineAndMultilineBubbleMatch() {
        val prefixed = msg.copy(fullText = "[3条][有人@我]小李: @小明，\n请看这里！")
        val notice = p.notice(prefixed, now)
        assertNotNull(notice)
        assertTrue(notice!!.mention)
        assertEquals("小李", notice.sender)

        val title = line("Demo 群（3）", 385, 80, width = 230)
        val sender = line("小李", 160, 260)
        val line1 = line("@小明,", 188, 298, 1)
        val line2 = line("请看这里!", 192, 336, 1)
        assertTrue(p.matches(listOf(title, sender, line1, line2), notice))

        val earlier = line("无关旧消息", 188, 200, 1)
        assertTrue(p.matches(listOf(title, earlier, sender, line1, line2), notice))
        assertFalse(p.matches(listOf(title, sender, line1), notice))
    }

    @Test fun momentSupportsHoursClockPhotoOffsetAndSplitLineReadback() {
        val baseStamp = java.time.LocalDateTime.of(2027, 1, 5, 11, 20)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val scope = p.copy(after = baseStamp - 10 * 3_600_000L)
        val who = line(scope.author, 170, 210)
        val marker = line(scope.marker, 170, 244)
        val photoStamp = line("2小时前", 170, 560)
        val secondPostStamp = line("3小时前", 170, 790)
        assertSame(photoStamp, scope.moment(listOf(who, marker, photoStamp, secondPostStamp), baseStamp))

        val todayClock = line("11:16", 170, 560)
        assertSame(todayClock, scope.moment(listOf(who, marker, todayClock), baseStamp))

        val staleClock = line("01:00", 170, 560)
        assertNull(scope.moment(listOf(who, marker, staleClock), baseStamp))

        assertTrue(scope.timelineCommentVisible(
            listOf(photoStamp, line("小明:", 160, 610), line("收到,朋友圈测试成功", 160, 646)),
            photoStamp.cy,
            "收到，朋友圈测试成功",
        ))
        assertTrue(scope.timelineCommentVisible(
            listOf(photoStamp, line("小明: 收到，朋友圈测试成功", 160, 610)),
            photoStamp.cy,
            "收到，朋友圈测试成功",
        ))
        assertFalse(scope.timelineCommentVisible(
            listOf(photoStamp, line("小张: 收到，朋友圈测试成功", 160, 610)),
            photoStamp.cy,
            "收到，朋友圈测试成功",
        ))
        assertFalse(scope.timelineCommentVisible(
            listOf(photoStamp, line("小明同学: 收到，朋友圈测试成功", 160, 610)),
            photoStamp.cy,
            "收到，朋友圈测试成功",
        ))
        assertFalse(scope.timelineCommentVisible(
            listOf(photoStamp, line("小明: 旧评论", 160, 610), line("小张: 收到，朋友圈测试成功", 160, 646)),
            photoStamp.cy,
            "收到，朋友圈测试成功",
        ))
    }

    @Test fun semanticDetailWorksWithoutFixedRasterAndMatchesSplitLineWithPhotoOffset() {
        val postAt = java.time.LocalDateTime.of(2027, 1, 5, 11, 16, 10)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val scope = p.copy(after = postAt - 600_000L)
        val detailLines = listOf(
            line("详情", 450, 79),
            line(scope.author, 156, 135),
            line(scope.marker, 156, 168),
            line("11:16", 156, 460),
        )
        assertTrue(scope.semanticDetailCandidate(detailLines, postAt + 120_000L))
        assertFalse(scope.semanticDetailCandidate(detailLines + line("另一段正文", 156, 200), postAt + 120_000L))
        assertFalse(scope.semanticDetailCandidate(detailLines + line("已有评论", 240, 540), postAt + 120_000L))

        val withPhotoComment = listOf(
            line(scope.author, 156, 135),
            line(scope.marker, 155, 166),
            line(scope.alias, 249, 520),
            line("11:18", 849, 520),
            line("收到,", 248, 550),
            line("朋友圈测试成功", 250, 582),
        )
        assertTrue(scope.detailCommentVisible(withPhotoComment, "收到，朋友圈测试成功", postAt + 120_000L, postAt + 125_000L))
        assertFalse(scope.detailCommentVisible(
            withPhotoComment.dropLast(1) + line("错误回复", 250, 582),
            "收到，朋友圈测试成功",
            postAt + 120_000L,
            postAt + 125_000L,
        ))
    }
}
