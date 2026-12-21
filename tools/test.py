#!/usr/bin/env python3
"""Exercise Hello World against the SDK without a device."""
import os
import sys
from pathlib import Path
import subprocess
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from android_sdk import android_platform

root = Path(__file__).resolve().parents[1]
java_home = os.environ.get('JAVA_HOME')
def tool(name):
    return str(Path(java_home) / 'bin' / name) if java_home else name
# The SDK's overlay classes use Android views. The tests never draw one,
# so the platform's stub classes are enough to compile and load them.
sdk_root = Path(os.environ.get('ANDROID_HOME', os.environ.get('ANDROID_SDK_ROOT', str(Path.home() / 'android-sdk'))))
try:
    platform = str(android_platform(sdk_root))
except ValueError as error:
    raise SystemExit(str(error)) from error
sources = [*sorted((root / 'sdk/src').rglob('*.java')), *sorted((root / 'src').rglob('*.java')), *sorted((root / 'tests').rglob('*.java'))]
with tempfile.TemporaryDirectory(prefix='kiosk-plugin-test-') as directory:
    subprocess.run([tool('javac'), '-encoding', 'UTF-8', '--release', '8', '-cp', platform, '-d', directory, *map(str, sources)], check=True)
    for test in ['agenda.ks.AgendaTest']:
        subprocess.run([tool('java'), '-ea', '-cp', os.pathsep.join([directory, platform]), test], check=True)

subprocess.run([sys.executable, str(root / 'tools/test_android_sdk.py')], check=True)

subprocess.run([sys.executable, str(root / 'tools/test_plugin_manifest.py')], check=True)

subprocess.run([sys.executable, str(root / "tools/test_plugin_assets.py")], check=True)

subprocess.run([sys.executable, str(root / "tools/test_community_plugins.py")], check=True)

# Kiosk Satellite refuses to install a manifest with a setting description over 400 characters ("Invalid description").
import json
def descriptions(node):
    if isinstance(node, dict):
        for key, value in node.items():
            if key == 'description' and isinstance(value, str):
                yield value
            yield from descriptions(value)
    elif isinstance(node, list):
        for value in node:
            yield from descriptions(value)
manifest = json.loads((root / 'kiosk-satellite-plugin.json').read_text())
long = [text[:60] for text in descriptions(manifest.get('settings', [])) if len(text) > 400]
assert not long, f'Setting descriptions over 400 characters: {long}'
print('Setting descriptions are within 400 characters.')
