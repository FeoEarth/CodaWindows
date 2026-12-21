#!/usr/bin/env python3
"""Translate an inherited HTTP CONNECT proxy for the Gradle wrapper and daemon."""
import os
import re
from urllib.parse import urlsplit

proxy = os.environ.get('HTTPS_PROXY') or os.environ.get('https_proxy')
if proxy and '-Dhttps.proxyHost=' not in os.environ.get('GRADLE_OPTS', ''):
    url = urlsplit(proxy)
    if url.scheme != 'http' or not re.fullmatch('[a-zA-Z0-9._:-]+', url.hostname or '') or url.username:
        raise SystemExit('Set GRADLE_OPTS explicitly for a non-HTTP or authenticated proxy')
    for scheme in ['https', 'http']:
        print(f'-D{scheme}.proxyHost={url.hostname} -D{scheme}.proxyPort={url.port or 80}')
