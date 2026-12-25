#!/usr/bin/env python3
"""Measurement branch only: clears android:debuggable in a built debug APK.

A release-like variant would be simpler, but AGP then shrinks the desugared java.time in the test
APK to what the tests call, and that copy wins class loading. ART's debuggable penalties come from
this flag at runtime, so clearing it after the build removes them and leaves the code alone.
"""
import struct, sys, zipfile

DEBUGGABLE = 0x0101000F


def patch(data):
  data = bytearray(data)
  at = struct.unpack_from("<H", data, 2)[0]
  resources, hits = [], 0
  while at < len(data):
    kind, header, size = struct.unpack_from("<HHI", data, at)
    if kind == 0x0180:
      resources = struct.unpack_from("<%dI" % ((size - header) // 4), data, at + header)
    elif kind == 0x0102:
      ext = at + header
      start, step, count = struct.unpack_from("<HHH", data, ext + 8)
      for i in range(count):
        attribute = ext + start + i * step
        name = struct.unpack_from("<I", data, attribute + 4)[0]
        if name < len(resources) and resources[name] == DEBUGGABLE:
          struct.pack_into("<I", data, attribute + 16, 0)
          hits += 1
    at += size
  if hits != 1:
    sys.exit("expected one debuggable attribute, found %d" % hits)
  return bytes(data)


with zipfile.ZipFile(sys.argv[1]) as source, zipfile.ZipFile(sys.argv[2], "w") as target:
  for entry in source.infolist():
    if entry.filename.startswith("META-INF/") and entry.filename.endswith((".SF", ".RSA", ".MF")):
      continue
    body = source.read(entry)
    if entry.filename == "AndroidManifest.xml":
      body = patch(body)
    info = zipfile.ZipInfo(entry.filename)
    info.compress_type = entry.compress_type
    target.writestr(info, body)
