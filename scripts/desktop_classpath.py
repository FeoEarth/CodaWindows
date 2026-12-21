#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Use one deterministic desktop classpath for startup, AppCDS and release tests."""
import os
from pathlib import Path
import re
import sys

# A Windows launch profile puts most startup classes in these jars. HotSpot
# checks the entries in order when matching each class to its archive source.
HOT = (
    'ui-desktop', 'coda-windows', 'runtime-desktop', 'skiko-awt',
    'kotlinx-coroutines-core-jvm', 'kotlin-stdlib', 'foundation-desktop',
    'ui-text-desktop', 'ui-graphics-desktop', 'jna', 'ui-skiko-desktop',
    'animation-desktop', 'foundation-layout-desktop', 'animation-core-desktop',
    'collection-jvm', 'material3-desktop', 'ui-unit-desktop',
)


def ordered(app):
    def priority(path):
        if not re.fullmatch(r'[A-Za-z0-9_.+-]+\.jar', path.name):
            raise ValueError('Invalid classpath entry: ' + path.name)
        module = re.split(r'-(?=[0-9])', path.stem, maxsplit=1)[0]
        return HOT.index(module) if module in HOT else len(HOT), path.name

    jars = sorted(app.glob('*.jar'), key=priority)
    if not jars or not (app / 'coda-launcher.jar').is_file():
        raise ValueError('Missing desktop launcher')
    return jars


def windows_classpath(app):
    return ';'.join('app\\' + path.name for path in ordered(app))


if __name__ == '__main__':
    app = Path(sys.argv[1])
    if sys.argv[2:] == ['--header']:
        print('static char desktopClasspath[] = R"(' + windows_classpath(app) + ')";')
    else:
        print(os.pathsep.join(map(str, ordered(app))))
