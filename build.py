#!/usr/bin/env python3
"""Build drive mode: paste Wave into src.html and write index.html.

    python3 build.py

Edit src.html, never index.html. Wave, this app's design language, is copied in
whole from design/wave.css (inline it, keep its markers). Refuses to build if the
page would contain a key.
"""
import pathlib, re, sys
HERE = pathlib.Path(__file__).resolve().parent
wave = (HERE / "design/wave.css").read_text()
src = (HERE / "src.html").read_text()
assert "/*WAVE*/" in src, "src.html has lost its /*WAVE*/ marker"
page = src.replace("/*WAVE*/", wave.strip())
if re.search(r"(sk-ant-|key=[0-9a-f]{20,}|[0-9a-f]{48})", page):
    sys.exit("A key-like string is in the page. Not building.")
(HERE / "index.html").write_text(page)
print("index.html written,", len(page), "bytes")
