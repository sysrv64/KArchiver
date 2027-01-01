"""Independent liblzma oracle for the stock continuous-LZMA2 carry fixture.

The Kotlin transaction test uses the same packed stream without changing its
bytes, moves only the file ends, and exercises full Molt recovery. This check
does not exercise Kotlin or WAL; it independently verifies the compressed
grammar and exact decoded bytes supporting that test's expected results.
"""
from hashlib import sha256
import lzma
from pathlib import Path
import unittest
import zlib


class MoltLzma2CarryFixtureTest(unittest.TestCase):
    def test_wider_raw_tails_are_exact_foreign_decoder_prefixes(self):
        fixture = (Path(__file__).resolve().parents[1] / "app/src/test/resources/molt"
                   / "lzma2-groups-replay.7z")
        archive = fixture.read_bytes()
        at = 32
        decoded = 0
        points = []
        while archive[at]:
            control = archive[at]
            points.append((at, decoded, control))
            n = int.from_bytes(archive[at + 1:at + 3], "big") + 1
            if control in (1, 2):
                at += 3 + n
                decoded += n
            else:
                self.assertGreaterEqual(control, 0x80)
                decoded += ((control & 31) << 16) + n
                at += (6 if control >= 0xC0 else 5)
                # Packed length is relative to the chunk's original start.
                start = points[-1][0]
                at += int.from_bytes(archive[start + 3:start + 5], "big") + 1

        def decode(raw):
            return lzma.decompress(raw, format=lzma.FORMAT_RAW,
                                   filters=[{"id": lzma.FILTER_LZMA2, "dict_size": 1 << 20}])

        original = decode(archive[32:at + 1])
        self.assertEqual(decoded, len(original))
        offsets = [0, 100001]
        reconstructed_lengths = []
        for index, carry in ((2, 32 * 1024), (4, 16 * 1024)):
            packed, plain, control = points[index]
            # This must be a continuous dictionary, not an independent reset.
            self.assertTrue(0x80 <= control < 0xE0)
            cut = plain + carry
            raw_tail = b"\x01" + (carry - 1).to_bytes(2, "big") + original[plain:cut] + b"\0"
            reconstructed = archive[32:packed] + raw_tail
            self.assertEqual(decode(reconstructed), original[:cut])
            reconstructed_lengths.append(len(reconstructed))
            offsets.append(cut)
        self.assertLess(reconstructed_lengths[0], reconstructed_lengths[1])
        self.assertLess(reconstructed_lengths[1], at - 31)
        offsets.append(len(original))

        payloads = [original[a:b] for a, b in zip(offsets, offsets[1:])]
        self.assertEqual([len(p) for p in payloads], [100001, 4122708, 4173552, 4186651])
        self.assertEqual([zlib.crc32(p) for p in payloads],
                         [2006350649, 3213421463, 1703973920, 2007603658])
        self.assertEqual([sha256(p).hexdigest() for p in payloads], [
            "93b345da0da5a0a6c88650d8406094dd38afca257e297d80dcc669a140f9da7d",
            "95296f25ea6b79a3514db80faeae6de70bd69a2e01e2af598916625d2c946c32",
            "b48716958820fcf3cbc70171d568f879bc31edf6a2e368d15a813ee9c3f194bb",
            "21d4b140c305e12a1217a25688599009e341488ed3cb4bb89946189ff85d6c69",
        ])


if __name__ == "__main__":
    unittest.main()
