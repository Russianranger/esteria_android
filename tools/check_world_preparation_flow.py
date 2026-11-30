#!/usr/bin/env python3
"""Static START ownership gate; complements Android component tests, never gameplay evidence."""
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1]


def code(text):
    return re.sub(r'//[^\n]*|/\*[\s\S]*?\*/|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'',
                  lambda match: ' ' * len(match.group()), text)


def end_brace(text, start):
    depth = 0
    for index in range(start, len(text)):
        if text[index] == '{':
            depth += 1
        elif text[index] == '}':
            depth -= 1
            if depth == 0:
                return index
    raise ValueError('unclosed Java owner body')


def body(text, name):
    match = re.search(r'private\s+void\s+' + re.escape(name) + r'\s*\([^)]*\)[^{]*\{', text)
    if not match:
        raise ValueError('missing preparation owner method: ' + name)
    start = text.index('{', match.start())
    return text[start + 1:end_brace(text, start)]


def verify(text):
    source = code(text)
    start = body(source, 'startLocalGame')
    protected = re.search(r'runPreparation\s*\(\s*START\s*,\s*\(\s*\)\s*->\s*\{', start)
    if not protected:
        raise ValueError('START must own prepared selection through runPreparation')
    opening = start.index('{', protected.start())
    closing = end_brace(start, opening)
    preparation = start[opening + 1:closing]
    if not re.search(r'\bselectPreparedWorld\s*\(', preparation):
        raise ValueError('START must select existing prepared components')
    for name in ('inspectStockClient', 'prepareStockRuntime', 'prepareServerRuntime', 'prepareWorld'):
        if re.search(r'\b' + name + r'\s*\(', start):
            raise ValueError('START must not invoke preparation orchestration: ' + name)
    game = re.search(r'\bGameSession\.begin\s*\(', start)
    if not game or game.start() <= closing:
        raise ValueError('GameSession must begin after prepared-selection ownership closes')
    # The owner's start and play loop may live in playGame, which both profiles' starts share.
    session = start
    handoff = re.search(r'\bplayGame\s*\(\s*owner\s*\)', start)
    if handoff and handoff.start() > game.start():
        session = body(source, 'playGame')
    if not re.search(r'runPreparation\s*\(\s*START\s*,\s*\(\s*\)\s*->\s*\{\s*owner\.start', session):
        raise ValueError('new session admission must retain observed cancellable read policy')
    owner = body(source, 'runPreparation')
    if not re.search(r'if\s*\(\s*activePreparationIo\s*!=\s*null\s*\)\s*\{\s*operation\.run\(\);\s*return;', owner):
        raise ValueError('nested preparation must retain the existing controller')
    if 'RuntimeReadPolicy.install' not in owner or not re.search(r'finally\s*\{[^}]*activePreparationIo\s*=\s*null', owner):
        raise ValueError('preparation read scope/controller cleanup is missing')


def main():
    text = (ROOT / 'app/src/main/java/io/github/russianranger/esteria/SessionService.java').read_text()
    verify(text)
    for previous, changed in (
        ('runPreparation(START,', 'unprotectedPreparation(START,'),
        ('selectPreparedWorld(selectedLocale);', 'prepareWorld(selectedLocale);'),
        ('runPreparation(START,()->{owner.start', 'unprotectedStartup(START,()->{owner.start'),
        ('if(activePreparationIo!=null){operation.run();return;}', 'if(false){operation.run();return;}'),
    ):
        if previous not in text:
            raise ValueError('flow mutation no longer targets production source')
        try:
            verify(text.replace(previous, changed, 1))
        except ValueError:
            pass
        else:
            raise ValueError('flow guard accepted an unprotected START mutation')
    print('PASS START selects prepared components without setup replay; fresh admission owns read policy; four bypass mutations rejected')


if __name__ == '__main__':
    main()
