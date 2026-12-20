"""Optional offline Mac check. Prints only fixed verdicts. No network or changes."""
from pathlib import Path
import json
import plistlib


def inspect_options(value, depth=0):
    if depth > 10:
        return set()
    if isinstance(value, (bytes, str)):
        if len(value) > 2_000_000:
            return set()
        try:
            if isinstance(value, bytes) and value.startswith((b'bplist', b'<?xml')):
                value = plistlib.loads(value)
            else:
                value = json.loads(value)
        except (ValueError, TypeError, OverflowError, RecursionError, plistlib.InvalidFileException):
            return set()
    found = set()
    if isinstance(value, dict):
        label = value.get('label')
        model = value.get('model')
        if isinstance(label, str) and label.strip().lower() == 'fastest' and isinstance(model,str) and model:
            found.add(model == 'sd-ultrafast')
        items = value.values()
    elif isinstance(value, list):
        items = value
    else:
        return set()
    for item in items:
        found.update(inspect_options(item, depth+1))
    return found


def main():
    pref = Path.home() / 'Library/Preferences/com.openai.sky.dive.plist'
    try:
        with pref.open('rb') as f:
            data = plistlib.load(f)
        result = inspect_options(data.get('skydive.startupModels'))
    except (OSError, ValueError, AttributeError, plistlib.InvalidFileException):
        result = set()
    if result == {True}:
        print('Cached Fastest matches sd-ultrafast. This does not establish account access or server support.')
    elif False in result:
        print('Different or conflicting Fastest mapping. Do not rely on the candidate name.')
    else:
        print('Inconclusive. No readable Fastest mapping in the local startup model cache.')


if __name__ == '__main__':
    main()
