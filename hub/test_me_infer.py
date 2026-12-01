import unittest

import me_infer


class CleanTest(unittest.TestCase):
    def test_drops_secrets_and_bad_sections(self):
        out = me_infer.clean([
            {"section": "Education", "field": "branch", "value": "Civil", "confidence": 0.9, "sensitive": False, "replaces": None},
            {"section": "Identity", "field": "phone", "value": "98765 43210", "confidence": 1, "sensitive": False, "replaces": None},
            {"section": "Made up", "field": "x", "value": "y", "confidence": 1, "sensitive": False, "replaces": None},
            {"section": "Health & well-being", "field": "sleep", "value": "late nights", "confidence": 3, "sensitive": False, "replaces": 4},
        ])
        self.assertEqual([f["field"] for f in out], ["branch", "sleep"])
        self.assertTrue(out[1]["sensitive"])          # health is always sensitive
        self.assertEqual(out[1]["confidence"], 1.0)   # clamped
        self.assertEqual(out[1]["replaces"], 4)


if __name__ == "__main__":
    unittest.main()
