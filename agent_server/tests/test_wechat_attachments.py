import base64
import hashlib
import io
import zipfile

import pytest

from app.services.wechat_attachments import AttachmentInput


def decode(name, data, *, original=False):
    return AttachmentInput(
        name=name, data=base64.b64encode(data).decode(),
        sha256=hashlib.sha256(data).hexdigest(), original=original,
    ).decode()


@pytest.mark.parametrize(("ext", "part"), [
    ("docx", "word/document.xml"), ("xlsx", "xl/workbook.xml"), ("pptx", "ppt/presentation.xml"),
])
def test_office_requires_right_container_and_no_macro(ext, part):
    doc = io.BytesIO()
    with zipfile.ZipFile(doc, "w") as archive:
        archive.writestr("[Content_Types].xml", b"<Types/>")
        archive.writestr(part, b"<stub/>")
    assert decode("客户资料." + ext, doc.getvalue()).kind == "file"
    with pytest.raises(ValueError):
        decode("资料." + ("pptx" if ext == "docx" else "docx"), doc.getvalue())
    with zipfile.ZipFile(doc, "a") as archive:
        archive.writestr("word/vbaProject.bin", b"test")
    with pytest.raises(ValueError):
        decode("资料." + ext, doc.getvalue())


def test_text_original_and_path_rules():
    assert decode("资料.txt", "说明".encode()).kind == "file"
    assert decode("产品.jpg", b"\xff\xd8\xff", original=True).kind == "image"
    for name in ("../资料.txt", "资料.pdf.txt", "https://example.org/test.txt", "a\u202e.txt"):
        with pytest.raises(ValueError):
            decode(name, b"text")
    for data in (b"\xff", b"\0", b"  "):
        with pytest.raises(ValueError):
            decode("资料.txt", data)
    with pytest.raises(ValueError):
        decode("资料.pdf", b"%PDF-test", original=True)
