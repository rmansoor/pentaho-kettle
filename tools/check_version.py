#!/usr/bin/env python3
"""Validate repository SemVer, reactor versions and exact Karaf pins without Maven."""
from pathlib import Path
import argparse
import re
import subprocess
import xml.etree.ElementTree as ET
from semver import Version

def check(root, tag=None):
    value = (root / 'VERSION').read_text().strip()
    version = Version.parse(value)
    if version.build:
        raise ValueError('Build provenance belongs in the release manifest, not Maven versions')
    if version.prerelease and version.prerelease != ('SNAPSHOT',) and not (
            len(version.prerelease) == 2 and version.prerelease[0] == 'rc'
            and version.prerelease[1].isdigit() and int(version.prerelease[1]) > 0):
        raise ValueError('Use -SNAPSHOT or -rc.N (N >= 1)')
    if tag and (tag != 'v' + value or version.prerelease == ('SNAPSHOT',)):
        raise ValueError('Release tag must match VERSION exactly; snapshots cannot be released')
    files = subprocess.run(['git', '-C', str(root), 'ls-files', '-z'], check=True,
                           capture_output=True, text=True).stdout.split('\0')
    count = 0
    for name in files:
        if not name or '/src/test/' in name or 'archetype-resources' in name:
            continue
        path = root / name
        if name == 'pom.xml' or name.endswith('/pom.xml'):
            doc = ET.parse(path).getroot()
            ns = {'m': 'http://maven.apache.org/POM/4.0.0'}
            own = doc.find('m:version', ns)
            if own is not None and own.text not in (value, '${project.version}', '${revision}'):
                raise ValueError(f'{name}: reactor version {own.text!r} != {value}')
            count += 1
        if '/src/main/feature/' in name and name.endswith('.xml'):
            feature = ET.parse(path).getroot()
            for element in feature.iter():
                if element.get('version', '').startswith(('[', '(')):
                    raise ValueError(f'{name}: Karaf feature ranges are forbidden')
                for link in re.findall(r'mvn:[^/\s<]+/[^/\s<]+/([^/\s<$]+)', element.text or ''):
                    if link.startswith(('[', '(')):
                        raise ValueError(f'{name}: Karaf Maven ranges are forbidden')
    return value, count

if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--tag')
    args = parser.parse_args()
    try:
        value, count = check(Path(__file__).resolve().parents[1], args.tag)
    except (ValueError, OSError, ET.ParseError) as error:
        parser.exit(1, str(error) + '\n')
    print(f'{value}: {count} reactor POMs verified')
