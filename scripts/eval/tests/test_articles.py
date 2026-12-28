import re
import unittest

from evalkit import articles


class ArticlePagesTest(unittest.TestCase):
    def test_the_published_pages_match_the_markdown(self):
        published = {p.name: p.read_text(encoding="utf-8") for p in articles.PAGES.glob("*.html")}
        self.assertEqual(sorted(published), sorted(articles.pages()))
        for name, text in articles.pages().items():
            self.assertEqual(published[name], text, f"{name}: run python -m evalkit.articles from scripts/eval")

    def test_every_local_link_has_a_page(self):
        for name, text in articles.pages().items():
            for url in re.findall(r'href="([^"]+)"', text):
                if "://" not in url:
                    self.assertTrue((articles.PAGES / url).is_file(), (name, url))

    def test_no_markdown_is_left_outside_the_code(self):
        for name, text in articles.pages().items():
            prose = re.sub(r"(?s)<(style|pre|code)>.*?</\1>", "", text)
            self.assertNotRegex(prose, r"\*\*|`|\]\(|(?m:^\s*\|)", name)


if __name__ == "__main__":
    unittest.main()
