from __future__ import annotations

import re
import pytest

from app.services.wechat_esp32_pinyin import PinyinPlanError, plan_esp32_pinyin_segments


def test_plan_esp32_pinyin_segments_general_chinese_reply_and_heteronyms():
    text = "你好，蓝色衬衣还有现货，很高兴为您服务！"
    segs = plan_esp32_pinyin_segments(text)
    assert "".join(s["expected_text"] + s["punctuation"] for s in segs) == text
    for s in segs:
        assert re.match(r"^[a-z]{1,40}$", s["pinyin"])
        assert s["candidate_index"] == 1
    # Verify heteronym "还有" -> "haiyou" (not "huanyou") and "服务" -> "fuwu"
    by_zh = {s["expected_text"]: s["pinyin"] for s in segs}
    assert by_zh["还有现货"] == "haiyouxianhuo"
    assert by_zh["很高兴为您服务"] == "hengaoxingweininfuwu"


def test_plan_esp32_pinyin_segments_long_clause_balanced_chunks_and_v_syllables():
    text = "绿色女装尺码齐全可以直接为您登记备注。"
    segs = plan_esp32_pinyin_segments(text)
    assert "".join(s["expected_text"] + s["punctuation"] for s in segs) == text
    assert len(segs) >= 3
    # No orphan 1-char segments in a 17-char clause
    assert all(2 <= len(s["expected_text"]) <= 5 for s in segs)
    # "绿" -> "lv" and "女" -> "nv"
    assert segs[0]["pinyin"].startswith("lvsen")


@pytest.mark.parametrize(
    "bad_text,expected_code",
    [
        ("", "EMPTY_TARGET_TEXT"),
        ("   ", "EMPTY_TARGET_TEXT"),
        ("，你好", "LEADING_PUNCTUATION_UNSUPPORTED"),
        ("订单号12345已收到。", "UNSUPPORTED_PINYIN_CHAR"),
        ("请查看 https://quukk.com", "UNSUPPORTED_PINYIN_CHAR"),
        ("支持微信、支付宝", "UNSUPPORTED_PINYIN_CHAR"),
    ],
)
def test_plan_esp32_pinyin_segments_fails_closed_on_unsupported_input(bad_text: str, expected_code: str):
    with pytest.raises(PinyinPlanError) as exc_info:
        plan_esp32_pinyin_segments(bad_text)
    assert exc_info.value.code == expected_code
