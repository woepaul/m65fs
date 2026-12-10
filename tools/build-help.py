#!/usr/bin/env python3
"""Builds m65.cmd's BASIC 65 keyword help (basic65-help.txt.gz) from the MEGA65 User's Guide.

Usage: tools/build-help.py [GUIDE] [OUT]
  GUIDE  a checkout of https://github.com/MEGA65/mega65-user-guide (default: fetched with git
         into target/mega65-user-guide)
  OUT    default target/basic65-help.txt.gz

The help is the guide's "BASIC Command Reference" (appendix-basic65.tex), as plain text. It is
licensed like the guide (GNU Free Documentation License 1.3 or later), so it is not part of
m65fs's image: it ships as a release file of its own, and m65.cmd fetches it on first use.

Format (UTF-8, one item a line, its first character says what it is):
  # ...        comment (source, licence)
  @NAME        a keyword (or system variable) starts: PRINT, PRINT#, DEF FN, ...
  :Label       a part: Format, Usage, Returns, Remarks, Example(s), ...
  -text        a list item (one paragraph)
  >text        a line to show as it is (code, tables)
   text        a paragraph (to wrap), after one space
"""
import gzip
import os
import re
import subprocess
import sys

REPO = "https://github.com/MEGA65/mega65-user-guide.git"

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def guide_dir(arg):
    if arg:
        return arg
    d = os.path.join(ROOT, "target", "mega65-user-guide")
    if os.path.isdir(os.path.join(d, ".git")):
        subprocess.run(["git", "-C", d, "pull", "-q", "--ff-only"], check=True)
    else:
        subprocess.run(["git", "clone", "-q", "--depth", "1", REPO, d], check=True)
    return d


def fragments(guide):
    """\\def\\unitdefinition{...} and the like from basic-fragments.tex."""
    defs = {}
    path = os.path.join(guide, "basic-fragments.tex")
    if os.path.exists(path):
        text = open(path, encoding="utf-8").read()
        for m in re.finditer(r"\\def\\(\w+)\{", text):
            body, _ = group(text, m.end() - 1)
            defs[m.group(1)] = body
    return defs


def group(text, i):
    """The contents of the {...} that starts at text[i], and the index after it."""
    assert text[i] == "{"
    depth = 0
    j = i
    while j < len(text):
        c = text[j]
        if c == "\\":
            j += 2
            continue
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return text[i + 1:j], j + 1
        j += 1
    return text[i + 1:], len(text)


SYMBOLS = {
    r"\$": "$", r"\#": "#", r"\%": "%", r"\&": "&", r"\_": "_", r"\{": "{", r"\}": "}",
    r"\textasciicircum": "^", r"\textasciitilde": "~", r"\textbackslash": "\\",
    r"$\uparrow$": "↑", r"$\leftarrow$": "←", r"$\pi$": "π", r"$\times$": "×",
    r"\uparrow": "↑", r"\leftarrow": "←", r"\pi": "π", r"\times": "×",
}
DROP_WITH_ARG = {"index", "label", "vref", "pageref", "bookvref", "includegraphics", "titleformat",
                 "setcounter", "setlength", "verbatimfont", "draw"}
KEEP_ARG = {"bf", "textbf", "texttt", "screentext", "screentextwide", "underline", "emph", "em", "tt",
            "megakey", "megakeywhite", "specialkey", "widekey", "uppercase"}


def inline(s, defs):
    """LaTeX of a paragraph as text."""
    s = re.sub(r"\\ifdefined\\printmanual(.*?)\\else.*?\\fi", r"\1", s, flags=re.S)
    s = re.sub(r"\s*on page\s*\\pageref\{appendix[^}]*\}", " in the appendix of the MEGA65 User's Guide", s)
    s = re.sub(r"\s*on page\s*\\pageref\{[^}]*\}", "", s)                     # "CHR$ on page 42": "CHR$"
    s = re.sub(r"\s*(appendix|page|section)\s*\\(vref|pageref|bookvref)\{[^}]*\}", r" the \1 in the MEGA65 User's Guide", s)
    for k, v in defs.items():
        s = re.sub(r"\\" + k + r"(?![A-Za-z])", lambda _m, v=v: v, s)
    out = []
    i = 0
    while i < len(s):
        c = s[i]
        if c == "\\":
            if s.startswith("\\\\", i):          # a line break (in key names: RUN\\STOP)
                out.append("/")
                i += 2
                continue
            m = re.match(r"\\([A-Za-z]+)\*?", s[i:])
            if not m:
                sym = s[i:i + 2]
                out.append(SYMBOLS.get(sym, sym[1:]))
                i += 2
                continue
            name = m.group(1)
            end = i + m.end()
            while end < len(s) and s[end] in " \t\n":       # TeX: spaces after a control word don't count
                end += 1
            m_end = end - i
            if "\\" + name in SYMBOLS:
                out.append(SYMBOLS["\\" + name])
                i += m_end
                continue
            j = i + m_end
            while j < len(s) and s[j] == "[":       # optional arguments
                j = s.index("]", j) + 1
            if name in DROP_WITH_ARG:
                while j < len(s) and s[j] == "{":
                    _, j = group(s, j)
                i = j
                continue
            if name in ("specialkey", "megakey", "megakeywhite", "widekey") and j < len(s) and s[j] == "{":
                body, j = group(s, j)
                if out and out[-1] and out[-1][-1].isalnum():
                    out.append(" ")
                out.append(inline(body, defs).upper())
                i = j
                continue
            i = j                                    # other commands: their arguments stay as text
            continue
        if c == "$":                                 # math: $x$
            end = s.find("$", i + 1)
            if end > 0:
                out.append(inline(s[i + 1:end], defs))
                i = end + 1
                continue
        if c in "{}":
            i += 1
            continue
        if c == "~":
            out.append(" ")
            i += 1
            continue
        out.append(c)
        i += 1
    t = "".join(out)
    t = t.replace("``", '"').replace("''", '"').replace("---", "—").replace("--", "–")
    return re.sub(r"[ \t\n]+", " ", t).strip()


def table(lines, defs):
    rows = []
    for row in " ".join(lines).split("\\\\"):
        row = row.replace("\\hline", "").strip()
        if not row:
            continue
        rows.append([inline(cell, defs) for cell in row.split("&")])
    if not rows:
        return []
    widths = [max(len(r[i]) if i < len(r) else 0 for r in rows) for i in range(max(map(len, rows)))]
    return [">  " + "  ".join(c.ljust(widths[i]) for i, c in enumerate(r)).rstrip() for r in rows]


def body(text, defs):
    """The lines of one part (after \\item [Label:])."""
    out = []
    para = []
    item = None          # the list item being collected

    def flush():
        nonlocal para, item
        if item is not None:
            t = inline(" ".join(item), defs)
            if t:
                out.append("-" + t)
            item = None
        if para:
            for piece in re.split(r"\\\\\s*\n", "\n".join(para)):      # \\ at a line's end: a new line
                t = inline(piece, defs)
                if t:
                    out.append(" " + t)
            para = []

    lines = text.split("\n")
    i = 0
    while i < len(lines):
        line = lines[i]
        st = line.strip()
        if st.startswith("\\begin{verbatim}"):
            flush()
            i += 1
            while i < len(lines) and not lines[i].strip().startswith("\\end{verbatim}"):
                out.append(">    " + lines[i].rstrip())
                i += 1
            i += 1
            continue
        if st.startswith("\\begin{tabular}"):
            flush()
            rows = []
            i += 1
            while i < len(lines) and not lines[i].strip().startswith("\\end{tabular}"):
                rows.append(lines[i])
                i += 1
            out.extend(table(rows, defs))
            i += 1
            continue
        if re.match(r"\\(begin|end)\{(itemize|enumerate|center|tcolorbox|description)\}", st) \
                or st.startswith("\\verbatimfont") or st.startswith("\\setlength") or st == "\\newpage":
            flush()
            i += 1
            continue
        if st.startswith("\\item"):
            flush()
            item = [st[len("\\item"):]]
            i += 1
            continue
        if not st:
            flush()
            i += 1
            continue
        if item is not None:
            item.append(st)
        else:
            para.append(line)
        i += 1
    flush()
    while out and out[-1].startswith(">") and not out[-1][1:].strip():
        out.pop()
    return out


def entries(tex, defs):
    start = tex.index("\\section{BASIC Command Reference}")
    rest = tex[start:]
    parts = re.split(r"\\subsection\{((?:[^{}]|\{[^{}]*\})*)\}", rest)
    for k in range(1, len(parts), 2):
        name = inline(parts[k], defs)
        text = parts[k + 1]
        m = re.search(r"\\begin\{description\}[^\n]*\n(.*)\\end\{description\}", text, re.S)
        if not m:
            continue
        items = re.split(r"^\\item\s*\[([^\]]*)\]", m.group(1), flags=re.M)
        lines = []
        for j in range(1, len(items), 2):
            label = items[j].strip().rstrip(":").replace("Remakrs", "Remarks")
            if label == "Token":
                continue
            lines.append(":" + label)
            lines.extend(body(items[j + 1], defs))
        if name != "FONT":                   # the guide's code font shows ~ as π (FONT: ASCII's ~)
            lines = [l.replace("~", "π") if l.startswith(">    ") else l for l in lines]
        yield name, lines


def main():
    guide = guide_dir(sys.argv[1] if len(sys.argv) > 1 else None)
    out = sys.argv[2] if len(sys.argv) > 2 else os.path.join(ROOT, "target", "basic65-help.txt.gz")
    tex = open(os.path.join(guide, "appendix-basic65.tex"), encoding="utf-8").read()
    try:
        rev = subprocess.run(["git", "-C", guide, "log", "-1", "--format=%h %cs"], capture_output=True,
                             text=True, check=True).stdout.strip()
    except (subprocess.CalledProcessError, FileNotFoundError):
        rev = "unknown"
    lines = [
        "# BASIC 65 keyword reference for m65.cmd, from the BASIC Command Reference (appendix-basic65.tex)",
        "# of the MEGA65 User's Guide, " + REPO + " (" + rev + ").",
        "# Copyright the MEGA65 User's Guide authors; licensed under the GNU Free Documentation License",
        "# v1.3 or later (https://www.gnu.org/licenses/fdl-1.3.en.html; the text: basic65-help-FDL-1.3.txt",
        "# in m65fs's release archives). Modified by m65fs (https://github.com/woepaul/m65fs,",
        "# tools/build-help.py): converted from LaTeX to plain text, the Token lines left out, references",
        "# to pages and appendices of the guide rewritten as such.",
    ]
    n = 0
    for name, body_lines in entries(tex, fragments(guide)):
        lines.append("@" + name)
        lines.extend(body_lines)
        n += 1
    os.makedirs(os.path.dirname(os.path.abspath(out)), exist_ok=True)
    data = ("\n".join(lines) + "\n").encode("utf-8")
    with open(out, "wb") as f:
        f.write(gzip.compress(data, 9, mtime=0))
    print(f"{out}: {n} keywords, {len(data)} bytes, {os.path.getsize(out)} gzipped")


if __name__ == "__main__":
    main()
