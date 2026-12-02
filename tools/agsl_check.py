#!/usr/bin/env python3
"""Compile every AGSL shader string in the Java sources with Skia, so a typo fails the build
instead of silently falling back to the plain rim on the phone.

Finds fields like:  private static final String AGSL = "" + "..." + "...";
Usage: python3 tools/agsl_check.py app/src/main/java   (needs: pip install skia-python)
"""
import pathlib, re, sys

import skia

FIELD = re.compile(r'String\s+(\w*AGSL\w*)\s*=\s*(.*?);\s*\n', re.S)
LITERAL = re.compile(r'"((?:[^"\\]|\\.)*)"')


def java_unescape(s):
    return s.encode().decode('unicode_escape')


def main(root):
    failed = checked = 0
    for f in sorted(pathlib.Path(root).rglob('*.java')):
        for name, body in FIELD.findall(f.read_text(encoding='utf-8')):
            src = ''.join(java_unescape(x) for x in LITERAL.findall(body))
            checked += 1
            try:
                eff = skia.RuntimeEffect.MakeForShader(src)
                ok = eff is not None
                err = '' if ok else 'returned None'
            except Exception as e:          # skia-python raises with the compiler message
                ok, err = False, str(e)
            print(('OK   ' if ok else 'FAIL ') + f'{f.name}:{name}' + ('' if ok else '\n' + err))
            failed += 0 if ok else 1
    print(f'{checked} shader(s), {failed} failed')
    return 1 if failed or checked == 0 else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else 'app/src/main/java'))
