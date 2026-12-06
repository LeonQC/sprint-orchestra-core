"""OCR is skipped only on PDF pages that have a text layer and no big image."""
from unittest.mock import patch

import fitz

from app.config import Settings
from app.ingest.docling_parser import _page_runs, _pages_needing_ocr, parse_attachment_sections

LINE = "This page was made on a computer, so its text can be read without OCR. " * 3


def _pdf(pages: list[str]) -> bytes:
    """Each page: "text", "blank" (like a scan), "text+big_image" or "text+small_image"."""
    document = fitz.open()
    for kind in pages:
        page = document.new_page()  # 595 x 842
        if kind.startswith("text"):
            page.insert_textbox(fitz.Rect(50, 50, 550, 300), LINE)
        if kind.endswith("image"):
            pixmap = fitz.Pixmap(fitz.csRGB, fitz.IRect(0, 0, 20, 20), False)
            pixmap.clear_with(200)
            # big: 300x300 is ~18% of the page, like a screenshot; small: 40x40 is ~0.3%, like an icon
            size = 300 if "big" in kind else 40
            page.insert_image(fitz.Rect(50, 400, 50 + size, 400 + size), pixmap=pixmap)
    data = document.tobytes()
    document.close()
    return data


def test_pages_needing_ocr():
    assert _pages_needing_ocr(_pdf(["text", "text"])) == (2, set())
    assert _pages_needing_ocr(_pdf(["text", "blank", "text"])) == (3, {2})
    assert _pages_needing_ocr(_pdf(["text+big_image", "text+small_image"])) == (2, {1})
    assert _pages_needing_ocr(b"not a pdf") is None


def test_page_runs_group_neighbours_with_the_same_need():
    assert _page_runs(5, {2, 3}) == [(1, 1, False), (2, 3, True), (4, 5, False)]
    assert _page_runs(2, set()) == [(1, 2, False)]


async def _docling_calls(data: bytes, **settings) -> list[tuple[bool, tuple[int, int] | None]]:
    """(do_ocr, page_range) of every Docling call the parser makes."""
    calls = []

    def fake_convert(data, filename, do_ocr, *rest, page_range=None):
        calls.append((do_ocr, page_range))
        return []

    with patch("app.ingest.docling_parser._convert_pdf_sections_sync", side_effect=fake_convert):
        await parse_attachment_sections(
            data, "doc.pdf", Settings(vlm_ocr_enabled=False, vlm_pdf_enabled=False, **settings)
        )
    return calls


ON = {"docling_do_ocr": True, "docling_skip_ocr_for_text_pdfs": True}


async def test_text_only_pdf_is_one_call_without_ocr():
    assert await _docling_calls(_pdf(["text", "text+small_image"]), **ON) == [(False, None)]


async def test_mixed_pdf_ocrs_only_the_pages_that_need_it():
    calls = await _docling_calls(_pdf(["text", "text+big_image", "blank", "text"]), **ON)
    assert calls == [(False, (1, 1)), (True, (2, 3)), (False, (4, 4))]


async def test_scan_is_one_call_with_ocr():
    assert await _docling_calls(_pdf(["blank", "blank"]), **ON) == [(True, None)]


async def test_switch_off_keeps_ocr_as_before():
    calls = await _docling_calls(_pdf(["text"]), docling_do_ocr=True, docling_skip_ocr_for_text_pdfs=False)
    assert calls == [(True, None)]


async def test_switch_never_turns_ocr_on():
    calls = await _docling_calls(_pdf(["blank"]), docling_do_ocr=False, docling_skip_ocr_for_text_pdfs=True)
    assert calls == [(False, None)]
