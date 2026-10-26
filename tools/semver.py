#!/usr/bin/env python3
"""Strict SemVer 2.0 validation and precedence, independent of upstream PDI lines.

Build metadata is retained for display but ignored for precedence and equality.
This module deliberately does not reinterpret old four-part Pentaho versions.
"""
import argparse
from dataclasses import dataclass
from functools import total_ordering
import re


NUM = r"(?:0|[1-9][0-9]*)"
PRE = rf"(?:{NUM}|[0-9]*[A-Za-z-][0-9A-Za-z-]*)"
PATTERN = re.compile(
    rf"({NUM})\.({NUM})\.({NUM})"
    rf"(?:-({PRE}(?:\.{PRE})*))?"
    r"(?:\+([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?",
    re.ASCII,
)


@total_ordering
@dataclass(frozen=True, eq=False)
class Version:
    major: int
    minor: int
    patch: int
    prerelease: tuple[str, ...] = ()
    build: tuple[str, ...] = ()

    def __post_init__(self):
        if any(type(n) is not int or n < 0 for n in (self.major, self.minor, self.patch)):
            raise ValueError("Version components must be nonnegative integers")
        if not isinstance(self.prerelease, tuple) or not isinstance(self.build, tuple):
            raise ValueError("Version identifiers must be tuples")
        if not PATTERN.fullmatch(str(self)):
            raise ValueError(f"Invalid semantic version: {self}")

    @classmethod
    def parse(cls, text):
        match = PATTERN.fullmatch(text)
        if not match:
            raise ValueError(f"Invalid semantic version: {text!r}; expected MAJOR.MINOR.PATCH[-prerelease]")
        major, minor, patch, pre, build = match.groups()
        return cls(int(major), int(minor), int(patch), tuple(pre.split('.')) if pre else (),
                   tuple(build.split('.')) if build else ())

    def __str__(self):
        value = f"{self.major}.{self.minor}.{self.patch}"
        if self.prerelease:
            value += "-" + ".".join(self.prerelease)
        if self.build:
            value += "+" + ".".join(self.build)
        return value

    def _key(self):
        pre = (1,) if not self.prerelease else (
            0, tuple((0, int(p)) if p.isascii() and p.isdigit() else (1, p) for p in self.prerelease)
        )
        return self.major, self.minor, self.patch, pre

    def __eq__(self, other):
        if not isinstance(other, Version):
            return NotImplemented
        return self._key() == other._key()

    def __lt__(self, other):
        if not isinstance(other, Version):
            return NotImplemented
        return self._key() < other._key()

    def __hash__(self):
        return hash(self._key())

    def bump(self, part):
        if part == "major":
            return Version(self.major + 1, 0, 0)
        if part == "minor":
            return Version(self.major, self.minor + 1, 0)
        if part == "patch":
            return Version(self.major, self.minor, self.patch + 1)
        raise ValueError("Bump must be major, minor or patch")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("versions", nargs="+", help="Strict SemVer values (without a v tag prefix)")
    parser.add_argument("--sort", action="store_true", help="Sort using SemVer precedence")
    args = parser.parse_args()
    try:
        versions = [Version.parse(v) for v in args.versions]
    except ValueError as error:
        parser.error(str(error))
    for version in sorted(versions) if args.sort else versions:
        print(version)


if __name__ == "__main__":
    main()
