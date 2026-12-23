"""Host-only static contracts; runtime dialog tests run in cloud Robolectric."""
import pathlib
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[1]
A = '{http://schemas.android.com/apk/res/android}'

class LyricsPathContracts(unittest.TestCase):
    def test_menu_preserves_repeat_then_adds_path(self):
        menu = ET.parse(ROOT / 'app/src/main/res/menu/lyrics_more.xml').getroot()
        self.assertEqual(['@+id/action_repeat', '@+id/action_view_path'],
                         [item.get(A + 'id') for item in menu])
        self.assertEqual('查看路径', menu[1].get(A + 'title'))

if __name__ == '__main__':
    unittest.main()
