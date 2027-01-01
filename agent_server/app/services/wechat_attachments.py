"""Native single-item WeChat transfers. No URLs, file paths or binary data in receipts."""
from __future__ import annotations

import base64
import binascii
import hashlib
import io
import re
import secrets
import zipfile
from dataclasses import dataclass

from pydantic import BaseModel, ConfigDict, Field, StrictBool

MAX_BYTES = 16 * 1024 * 1024
MAX_WIRE = 4 * ((MAX_BYTES + 2) // 3) + 8192
METHOD = "wechat.attachment"
TYPES = {
    "jpg": ("image", "image/jpeg"), "jpeg": ("image", "image/jpeg"),
    "png": ("image", "image/png"), "mp4": ("video", "video/mp4"),
    "txt": ("file", "text/plain"),
    "pdf": ("file", "application/pdf"),
    "docx": ("file", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    "xlsx": ("file", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
    "pptx": ("file", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
}
OFFICE = {"docx": "word/document.xml", "xlsx": "xl/workbook.xml", "pptx": "ppt/presentation.xml"}


class AttachmentInput(BaseModel):
    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    name: str = Field(min_length=3, max_length=90)
    sha256: str = Field(pattern="^[0-9a-f]{64}$")
    original: StrictBool = False
    data: str = Field(min_length=4, max_length=MAX_WIRE, repr=False)

    def decode(self) -> Attachment:
        ext = self.name.rsplit(".", 1)[-1].lower()
        if ext not in TYPES or not re.fullmatch(r"[\w][\w ()（）\-]{0,83}\.[A-Za-z0-9]+", self.name):
            raise ValueError("unsafe filename")
        kind, mime = TYPES[ext]
        if self.original and kind != "image":
            raise ValueError("only photos have original mode")
        raw = base64.b64decode(self.data, validate=True)
        if not 0 < len(raw) <= MAX_BYTES or hashlib.sha256(raw).hexdigest() != self.sha256:
            raise ValueError("invalid payload")
        valid = {
            "image/jpeg": raw.startswith(b"\xff\xd8\xff"),
            "image/png": raw.startswith(b"\x89PNG\r\n\x1a\n"),
            "video/mp4": raw[4:8] == b"ftyp" and len(raw) >= 16,
            "application/pdf": raw.startswith(b"%PDF-"),
        }.get(mime, False)
        if ext == "txt":
            valid = b"\x00" not in raw and bool(raw.decode("utf-8").strip())
        if ext in OFFICE:
            try:
                with zipfile.ZipFile(io.BytesIO(raw)) as z:
                    names = z.namelist()
                    valid = (OFFICE[ext] in names and "[Content_Types].xml" in names
                             and not any(n.lower().endswith("vbaproject.bin") for n in names))
            except (zipfile.BadZipFile, OSError, binascii.Error):
                valid = False
        if not valid:
            raise ValueError("file type mismatch")
        return Attachment(raw, self.name, self.sha256, self.original, kind, mime)


@dataclass(frozen=True, repr=False)
class Attachment:
    raw: bytes
    name: str
    sha256: str
    original: bool
    kind: str
    mime: str

    @property
    def label(self):
        return {"image": "[图片]", "video": "[视频]", "file": "[文件]"}[self.kind] + " " + self.name

    def evidence(self, customer_ref: str):
        return dict(name=self.name, sha256=self.sha256, original=self.original, kind=self.kind,
                    size=len(self.raw), mime=self.mime, customer_ref=customer_ref)


async def transfer(hub, device, media, stable, subscription, binding, check, on_commit, proof, *,
                   dispatch=None, expected_session=None):
    """Only commit may send. Keep every chunk and both UI phases on one socket."""
    sess = hub.get_session(device)
    method = "wechat.dispatchAttachment" if dispatch is not None else METHOD
    if not sess or (expected_session is not None and sess is not expected_session) or method not in (sess.supported_methods or ()):
        return "failed", "ATTACHMENT_UNSUPPORTED", "手机未启用附件发送，请升级或转人工"
    tx = secrets.token_hex(16)
    base = dict(transfer=tx, expected_stable_contact_id=stable,
                expected_subscription_id=subscription, expected_binding_version=binding)

    if dispatch is not None:
        base["dispatch"] = dispatch

    async def rpc(phase, timeout=12, **payload):
        result = await hub.call_rpc(device, method, dict(**base, phase=phase, **payload,
                                    deadline_ms=(timeout - 1) * 1000), timeout=timeout, session=sess)
        return result if isinstance(result, dict) else {}

    def rejected(result):
        code = str(result.get("error_code") or "")
        return ("failed", code if re.fullmatch("[A-Z_0-9]{3,64}", code) else "ATTACHMENT_NOT_READY",
                "附件未发出，请检查手机上的客户、文件选择和微信权限")

    commit_started = False
    try:
        for pos in range(0, len(media.raw), 192 * 1024):
            chunk = media.raw[pos:pos + 192 * 1024]
            res = await rpc("chunk", offset=pos, data=base64.b64encode(chunk).decode(),
                            meta=proof["attachment"])
            if res.get("ok") is not True or res.get("transfer") != tx or res.get("offset") != pos + len(chunk):
                return rejected(res)
        ok, state, code, detail = await check()
        if not ok:
            return state, code, detail
        ready = await rpc("prepare", timeout=45)
        token = ready.get("ticket")
        if (ready.get("ok") is not True or ready.get("transfer") != tx or ready.get("sha256") != media.sha256
                or not isinstance(token, str) or not re.fullmatch("[a-f0-9]{32}", token)):
            return rejected(ready)
        proof.update(pre_tap_target_verified=True, pre_tap_attachment_verified=True)
        ok, state, code, detail = await check()
        if not ok:
            return state, code, detail
        commit_started = True
        on_commit()
        result = await rpc("commit", timeout=65, ticket=token)
        if dispatch is not None and result.get("transfer") == tx:
            proof["receipt"] = result.get("receipt")
        if result.get("not_clicked") is True and result.get("ok") is False and result.get("transfer") == tx:
            proof["tap_send_ok"] = False
            return rejected(result)
        displayed = (result.get("ok") is True and result.get("transfer") == tx
                     and result.get("sha256") == media.sha256 and result.get("stable_contact_id") == stable
                     and result.get("binding_version") == binding and result.get("tap_send_ok") is True
                     and result.get("post_send_ui_verdict") == "ui_displayed"
                     and result.get("new_outgoing_card") is True)
        proof.update(tap_send_ok=True if displayed else None,
                     post_send_ui_verdict="ui_displayed" if displayed else "unknown",
                     post_send_ui_visible=True if displayed else None)
        if displayed:
            return "ui_displayed", "", ""
        return "unknown", "SEND_RESULT_UNKNOWN", "未核实新附件气泡，禁止自动重发"
    finally:
        if not commit_started:
            try:
                await rpc("abort", timeout=4)
            except Exception:
                pass
