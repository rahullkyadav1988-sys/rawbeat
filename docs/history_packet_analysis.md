# WHOOP 4.0 Historical Packet Analysis (`0x2F` & `0x31`)

- **Source capture:** `captures/whoop_history_test_20261231T050711Z.jsonl`
- **Total packets:** `104` (`104/104` CRC-valid)
- **Safety status:** Read-only offline analysis (zero `0x17` trim commands sent)

## Packet Type Counts

| Packet Type | Count | Notes |
| --- | ---: | --- |
| `0x24` | `1` | Command response / ACK |
| `0x2F` | `3` | Historical record frame |
| `0x30` | `14` | Event frame |
| `0x31` | `6` | Metadata / trim / stats frame |
| `0x32` | `80` | Buffered console / debug log |

## `0x2F` Historical Frames (3)

### `0x2F` #1 (line 35, len=104, subtype=0x18, crcValid=True)
- Received: `2026-12-31T05:07:12.170Z` on `61080005-8D6D-82B8-614A-1C8CB0F8DCC6`
- Candidate Unix UTC timestamps: offset `11` → `1798692160` (`2026-12-31T04:42:40Z`)
- Sample candidate fields: byte[12]=`221` (`0xDD`), byte[14]=`107` (`0x6B`), u16_le[12..13]=`13789`

```text
  00 (0x00): AA 64 00 A1 2F 18 05 8C 19 CE 01 40 DD 35 6B 08  .d../......@.5k.
  16 (0x10): 5A 04 18 9A 01 53 00 00 00 00 00 00 00 00 00 00  Z....S..........
  32 (0x20): 61 E8 09 B7 F9 D6 D9 3F 3D 42 A5 3E 0A 8F 45 BF  a......?=B.>..E.
  48 (0x30): 48 31 FC 3E 00 80 AC C6 3D 42 A5 3E 0A 8F 45 BF  H1.>....=B.>..E.
  64 (0x40): 48 31 FC 3E F8 01 2C 02 FA 01 24 02 85 01 F0 08  H1.>..,...$.....
  80 (0x50): 01 0C 02 0C 01 00 00 00 00 09 00 80 33 00 00 00  ............3...
  96 (0x60): 00 00 00 00 D5 1A 86 52                          .......R
```

### `0x2F` #2 (line 36, len=104, subtype=0x18, crcValid=True)
- Received: `2026-12-31T05:07:12.171Z` on `61080005-8D6D-82B8-614A-1C8CB0F8DCC6`
- Candidate Unix UTC timestamps: offset `11` → `1798692161` (`2026-12-31T04:42:41Z`)
- Sample candidate fields: byte[12]=`221` (`0xDD`), byte[14]=`107` (`0x6B`), u16_le[12..13]=`13789`

```text
  00 (0x00): AA 64 00 A1 2F 18 05 8D 19 CE 01 41 DD 35 6B 10  .d../......A.5k.
  16 (0x10): 55 C2 44 9A 01 55 00 00 00 00 00 00 00 00 00 00  U.D..U..........
  32 (0x20): 61 DB 07 B9 11 4F C9 3F 3D 02 44 BF B8 DE 49 BD  a....O.?=.D...I.
  48 (0x30): 66 E6 D6 BE 00 20 F6 C6 3D 02 44 BF B8 DE 49 BD  f.... ..=.D...I.
  64 (0x40): 66 E6 D6 BE FA 01 2C 02 2F 02 2F 02 85 01 F0 08  f.....,././.....
  80 (0x50): 01 0C 02 0C 01 00 00 00 00 09 00 80 33 00 00 00  ............3...
  96 (0x60): 00 00 00 00 A0 BA FA 11                          ........
```

### `0x2F` #3 (line 37, len=104, subtype=0x18, crcValid=True)
- Received: `2026-12-31T05:07:12.198Z` on `61080005-8D6D-82B8-614A-1C8CB0F8DCC6`
- Candidate Unix UTC timestamps: offset `11` → `1798692162` (`2026-12-31T04:42:42Z`)
- Sample candidate fields: byte[12]=`221` (`0xDD`), byte[14]=`107` (`0x6B`), u16_le[12..13]=`13789`

```text
  00 (0x00): AA 64 00 A1 2F 18 05 8E 19 CE 01 42 DD 35 6B 18  .d../......B.5k.
  16 (0x10): 50 60 80 9A 01 55 00 00 00 00 00 00 00 00 00 00  P`...U..........
  32 (0x20): 61 DB 07 B9 B4 C5 DF 3F B8 C2 1E BF 8F C2 7D BC  a......?......}.
  48 (0x30): 3D 0A C8 3C 00 00 00 00 B8 C2 1E BF 8F C2 7D BC  =..<..........}.
  64 (0x40): 3D 0A C8 3C F4 01 2C 02 ED 01 25 02 85 01 F0 A8  =..<..,...%.....
  80 (0x50): 01 0C 02 0C 01 00 00 00 00 09 00 80 33 00 00 00  ............3...
  96 (0x60): 00 00 00 00 C0 3C 6D 9C                          .....<m.
```

## `0x31` Metadata Frames (6)

### `0x31` #1 (line 2, len=48, subtype=0xD5, crcValid=True)
- Received: `2026-12-31T05:07:12.049Z` on `61080005-8D6D-82B8-614A-1C8CB0F8DCC6`
- Candidate Unix UTC timestamps: offset `7` → `1798693632` (`2026-12-31T05:07:12Z`)

```text
  00 (0x00): AA 2C 00 52 31 D5 01 00 E3 35 6B A0 57 06 00 00  .,.R1....5k.W...
  16 (0x10): 00 10 00 00 00 02 00 00 00 29 00 00 00 11 00 00  .........)......
  32 (0x20): 00 06 00 00 00 00 00 00 00 08 06 00 02 D5 DF 08  ................
```

### `0x31` #2 (line 100, len=32, subtype=0xD6, crcValid=True)
- Received: `2026-12-31T05:07:12.473Z` on `61080005-8D6D-82B8-614A-1C8CB0F8DCC6`
- Candidate Unix UTC timestamps: offset `7` → `1798693632` (`2026-12-31T05:07:12Z`)

```text
  00 (0x00): AA 1C 00 AB 31 D6 02 00 E3 35 6B 28 7D 61 00 00  ....1....5k(}a..
  16 (0x10): 00 D4 2F 00 00 18 00 00 00 00 00 00 25 BD 58 25  ../.........%.X%
```

### `0x31` #3 (line 101, len=32, subtype=0xD7, crcValid=True)
- Received: `2026-12-31T05:07:17.325Z` on `61080005-8D6D-82B8-614A-1C8CB0F8DCC6`
- Candidate Unix UTC timestamps: offset `7` → `1798693637` (`2026-12-31T05:07:17Z`)

```text
  00 (0x00): AA 1C 00 AB 31 D7 02 05 E3 35 6B D8 7C 61 00 00  ....1....5k.|a..
  16 (0x10): 00 D4 2F 00 00 18 00 00 00 00 00 00 DE 44 58 43  ../..........DXC
```

### `0x31` #4 (line 102, len=32, subtype=0xD8, crcValid=True)
- Received: `2026-12-31T05:07:22.335Z` on `61080005-8D6D-82B8-614A-1C8CB0F8DCC6`
- Candidate Unix UTC timestamps: offset `7` → `1798693642` (`2026-12-31T05:07:22Z`)

```text
  00 (0x00): AA 1C 00 AB 31 D8 02 0A E3 35 6B 80 7C 61 00 00  ....1....5k.|a..
  16 (0x10): 00 D4 2F 00 00 18 00 00 00 00 00 00 6F A3 4A D5  ../.........o.J.
```

### `0x31` #5 (line 103, len=32, subtype=0xD9, crcValid=True)
- Received: `2026-12-31T05:07:27.345Z` on `61080005-8D6D-82B8-614A-1C8CB0F8DCC6`
- Candidate Unix UTC timestamps: offset `7` → `1798693647` (`2026-12-31T05:07:27Z`)

```text
  00 (0x00): AA 1C 00 AB 31 D9 02 0F E3 35 6B 30 7C 61 00 00  ....1....5k0|a..
  16 (0x10): 00 D4 2F 00 00 18 00 00 00 00 00 00 F1 AE 64 40  ../...........d@
```

### `0x31` #6 (line 104, len=32, subtype=0xDA, crcValid=True)
- Received: `2026-12-31T05:07:32.325Z` on `61080005-8D6D-82B8-614A-1C8CB0F8DCC6`
- Candidate Unix UTC timestamps: offset `7` → `1798693652` (`2026-12-31T05:07:32Z`)

```text
  00 (0x00): AA 1C 00 AB 31 DA 02 14 E3 35 6B E8 7B 61 00 00  ....1....5k.{a..
  16 (0x10): 00 D4 2F 00 00 18 00 00 00 00 00 00 3F 8E FB C8  ../.........?...
```

## Next Steps Before Wiring Live History Sync

- Cross-check `0x2F` payload offsets against a fresh capture containing known on-wrist activity/sleep intervals.
- Confirm whether `0x2F` carries compressed/sub-second sensor records or summary records on this firmware version.
- Keep `0x17` (`HISTORICAL_DATA_RESULT` ACK/trim) disabled until decoded records are verified 100%.
