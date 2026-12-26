from __future__ import annotations

import re
from typing import Any

from pypinyin import Style, lazy_pinyin

SUPPORTED_PUNCTUATION = frozenset("，,。.？?！!：:；;")
_CJK_RE = re.compile(r"^[\u4e00-\u9fff]+$")
_PINYIN_ALPHA_RE = re.compile(r"^[a-z]{1,40}$")

# High-confidence customer-service phrases kept intact before balanced chunking
_PREFERRED_PHRASES: tuple[tuple[str, str], ...] = (
    ("请问还有什么可以帮您", "qingwenhaiyoushenmekeyibangnin"),
    ("很高兴为您服务", "hengaoxingweininfuwu"),
    ("马上为您处理", "mashangweininchuli"),
    ("谢谢您的反馈", "xiexienindefankui"),
    ("已经为您记录", "yijingweininjilu"),
    ("感谢您的支持", "ganxienindezhichi"),
    ("蓝色衬衣", "lansechenyi"),
    ("还有现货", "haiyouxianhuo"),
    ("请问需要", "qingwenxuyao"),
    ("什么尺码", "shenmechima"),
    ("请稍等", "qingshaodeng"),
    ("已收到", "yishoudao"),
    ("没问题", "meiwenti"),
    ("可以的", "keyide"),
    ("您好", "ninhao"),
    ("你好", "nihao"),
    ("谢谢", "xiexie"),
    ("好的", "haode"),
    ("收到", "shoudao"),
)


class PinyinPlanError(ValueError):
    def __init__(self, code: str, reason_zh: str) -> None:
        super().__init__(f"{code}: {reason_zh}")
        self.code = code
        self.reason_zh = reason_zh


def _balanced_cjk_chunks(clause: str, max_chars: int = 5) -> list[str]:
    """Splits a CJK run into balanced 2..max_chars chunks without leaving an orphan 1-char tail."""
    n = len(clause)
    if n == 0:
        return []
    if n <= max_chars:
        return [clause]
    out: list[str] = []
    pos = 0
    while pos < n:
        rem = n - pos
        if rem <= max_chars:
            out.append(clause[pos:])
            break
        if rem == max_chars + 1:
            # e.g. 6 chars with max_chars=5 -> 3 + 3 instead of 5 + 1
            half = rem // 2
            out.append(clause[pos : pos + half])
            out.append(clause[pos + half :])
            break
        step = 4 if rem - 4 >= 2 else 3
        out.append(clause[pos : pos + step])
        pos += step
    return out


def _clause_to_segments(clause: str) -> list[tuple[str, str]]:
    """Converts a pure-CJK clause into (expected_text, ascii_pinyin) pairs."""
    pairs: list[tuple[str, str]] = []
    pos = 0
    n = len(clause)
    raw_buf_start = 0

    def flush_raw(end_idx: int) -> None:
        nonlocal raw_buf_start
        if end_idx <= raw_buf_start:
            return
        sub = clause[raw_buf_start:end_idx]
        for chunk in _balanced_cjk_chunks(sub, max_chars=5):
            syllables = lazy_pinyin(chunk, style=Style.NORMAL, v_to_u=False, errors="ignore")
            py = "".join(s.replace("ü", "v").lower() for s in syllables)
            if not _PINYIN_ALPHA_RE.match(py):
                # Split further into 2..3 char pieces if pinyin exceeded 40 chars
                for mini in _balanced_cjk_chunks(chunk, max_chars=3):
                    mini_syl = lazy_pinyin(mini, style=Style.NORMAL, v_to_u=False, errors="ignore")
                    mini_py = "".join(s.replace("ü", "v").lower() for s in mini_syl)
                    if not _PINYIN_ALPHA_RE.match(mini_py):
                        raise PinyinPlanError(
                            "UNSUPPORTED_PINYIN_CHAR",
                            "硬件拼音分段无法生成纯小写字母拼音，请关闭硬件拼音开关使用常规受控输入法",
                        )
                    pairs.append((mini, mini_py))
            else:
                pairs.append((chunk, py))
        raw_buf_start = end_idx

    while pos < n:
        matched = next(
            ((zh, py) for zh, py in _PREFERRED_PHRASES if clause.startswith(zh, pos)),
            None,
        )
        if matched is not None:
            flush_raw(pos)
            pairs.append(matched)
            pos += len(matched[0])
            raw_buf_start = pos
        else:
            pos += 1
    flush_raw(n)
    return pairs


def plan_esp32_pinyin_segments(target_text: str) -> list[dict[str, Any]]:
    """
    Plans deterministic phrase-level ESP32 BLE HID pinyin segments for `target_text`.
    Fails closed with `PinyinPlanError` before touching the device if `target_text` is empty,
    starts with punctuation, or contains digits/English/symbols outside `SUPPORTED_PUNCTUATION`.
    """
    clean = (target_text or "").strip()
    if not clean:
        raise PinyinPlanError("EMPTY_TARGET_TEXT", "草稿内容为空，无法执行硬件拼音填入")

    if clean[0] in SUPPORTED_PUNCTUATION:
        raise PinyinPlanError(
            "LEADING_PUNCTUATION_UNSUPPORTED",
            "草稿不能以标点符号开头，请修改或使用常规受控输入法发送",
        )

    for ch in clean:
        if ch not in SUPPORTED_PUNCTUATION and not ("\u4e00" <= ch <= "\u9fff"):
            raise PinyinPlanError(
                "UNSUPPORTED_PINYIN_CHAR",
                f"硬件拼音草稿仅支持中文与常规标点（，。？！：；），检测到「{ch}」，请关闭硬件拼音开关使用常规受控输入法",
            )

    segments: list[dict[str, Any]] = []
    pos = 0
    n = len(clean)
    while pos < n:
        cjk_start = pos
        while pos < n and clean[pos] not in SUPPORTED_PUNCTUATION:
            pos += 1
        clause = clean[cjk_start:pos]
        punct_start = pos
        while pos < n and clean[pos] in SUPPORTED_PUNCTUATION:
            pos += 1
        trailing_punct = clean[punct_start:pos]

        if not clause or not _CJK_RE.match(clause):
            raise PinyinPlanError("INVALID_CJK_CLAUSE", "中文分句为空或包含不支持字符")

        clause_pairs = _clause_to_segments(clause)
        for idx, (zh, py) in enumerate(clause_pairs):
            is_last = idx == len(clause_pairs) - 1
            segments.append(
                {
                    "pinyin": py,
                    "expected_text": zh,
                    "candidate_index": 1,
                    "punctuation": trailing_punct if is_last else "",
                }
            )

    reconstructed = "".join(s["expected_text"] + s["punctuation"] for s in segments)
    if reconstructed != clean:
        raise PinyinPlanError("SEGMENT_TARGET_MISMATCH", "服务端拼音分段拼接结果与目标草稿不一致")
    return segments
