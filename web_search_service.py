import re
import html
import time
import urllib.parse
import xml.etree.ElementTree as ET
from collections import OrderedDict
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime
from typing import Dict, Any, List, Tuple
import requests
from requests.adapters import HTTPAdapter

_SEARCH_SESSION = requests.Session()
_SEARCH_ADAPTER = HTTPAdapter(pool_connections=16, pool_maxsize=32)
_SEARCH_SESSION.mount("https://", _SEARCH_ADAPTER)
_SEARCH_SESSION.mount("http://", _SEARCH_ADAPTER)

_SEARCH_CACHE: "OrderedDict[str, Tuple[float, List[Dict[str, str]]]]" = OrderedDict()
_SEARCH_CACHE_TTL = 180.0
_SEARCH_CACHE_MAX = 64

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/128.0.0.0 Safari/537.36"
)

# Keywords signaling that the user's question benefits from live Internet/Google search
REALTIME_KEYWORDS = (
    "hôm nay", "hôm qua", "mới nhất", "gần đây", "hiện tại", "hiện nay", "bây giờ",
    "năm 2025", "năm 2026", "2026", "tuần này", "tháng này", "vừa qua", "cập nhật",
    "tin tức", "thời sự", "báo mới", "giá vàng", "giá xăng", "giá dầu", "tỷ giá",
    "bitcoin", "btc", "eth", "chứng khoán", "vn-index", "vnindex", "cổ phiếu",
    "bóng đá", "tỷ số", "kết quả trận", "lịch thi đấu", "world cup", "ngoại hạng anh",
    "ai là", "tổng thống", "thủ tướng", "chủ tịch", "giá bán", "bao nhiêu tiền",
    "tra google", "tìm trên google", "tìm google", "tìm kiếm", "google", "trên mạng",
    "đang chiếu", "phim mới", "iphone", "samsung", "ra mắt", "lịch nghỉ lễ", "xổ số",
    "vietlott", "điểm chuẩn", "kết quả thi", "sự kiện", "thời tiết"
)

EXPLICIT_SEARCH_PREFIX = re.compile(
    r"^(?:tra\s+google|tìm\s+(?:kiếm\s+)?(?:trên\s+)?(?:google|gg|mạng|internet)|search\s+(?:google\s+)?|hỏi\s+google|lên\s+google\s+tìm)\s*(?:về|cho\s+tôi|giúp\s+tôi)?\s*",
    re.IGNORECASE,
)


def clean_html_text(raw: str) -> str:
    if not raw:
        return ""
    text = re.sub(r"<script[\s\S]*?</script>", " ", raw, flags=re.IGNORECASE)
    text = re.sub(r"<style[\s\S]*?</style>", " ", text, flags=re.IGNORECASE)
    text = re.sub(r"<[^>]+>", " ", text)
    text = html.unescape(text)
    return re.sub(r"\s+", " ", text).strip()


def extract_domain(url: str) -> str:
    try:
        host = urllib.parse.urlparse(url).netloc.lower()
        return host[4:] if host.startswith("www.") else host
    except Exception:
        return "web"


class WebSearchService:
    """Fast, free, zero-quota live Internet search aggregator (Google News + Bing Web + Wikipedia)."""

    @staticmethod
    def should_search_web(query: str, force: bool = False) -> bool:
        if force:
            return True
        q = (query or "").lower().strip()
        if len(q) < 4:
            return False
        if EXPLICIT_SEARCH_PREFIX.search(q):
            return True
        return any(kw in q for kw in REALTIME_KEYWORDS)

    @staticmethod
    def clean_query(query: str) -> str:
        q = EXPLICIT_SEARCH_PREFIX.sub("", (query or "").strip()).strip(" ?.!:,")
        return q or (query or "").strip()

    @staticmethod
    def search_bing_web(query: str, limit: int = 5) -> List[Dict[str, str]]:
        """Fetch live web search results & snippets via Bing RSS (fast, reliable, direct URLs)."""
        results = []
        try:
            r = _SEARCH_SESSION.get(
                "https://www.bing.com/search",
                params={"format": "rss", "q": query, "setlang": "vi"},
                headers={"User-Agent": USER_AGENT, "Accept-Language": "vi-VN,vi;q=0.9,en;q=0.8"},
                timeout=6,
            )
            if r.status_code != 200 or not r.content:
                return results
            root = ET.fromstring(r.content)
            for item in root.findall(".//item")[:limit]:
                title = clean_html_text(item.findtext("title") or "")
                snippet = clean_html_text(item.findtext("description") or "")
                link = (item.findtext("link") or "").strip()
                pub = (item.findtext("pubDate") or "").strip()
                if title and link:
                    results.append({
                        "title": title,
                        "snippet": snippet,
                        "url": link,
                        "source": extract_domain(link),
                        "published": pub,
                        "engine": "web",
                    })
        except Exception:
            pass
        return results

    @staticmethod
    def search_google_news(query: str, limit: int = 5) -> List[Dict[str, str]]:
        """Fetch real-time headlines & news directly from Google News Vietnam RSS."""
        results = []
        try:
            r = _SEARCH_SESSION.get(
                "https://news.google.com/rss/search",
                params={"q": query, "hl": "vi", "gl": "VN", "ceid": "VN:vi"},
                headers={"User-Agent": USER_AGENT},
                timeout=6,
            )
            if r.status_code != 200 or not r.content:
                return results
            root = ET.fromstring(r.content)
            for item in root.findall(".//item")[:limit]:
                title = clean_html_text(item.findtext("title") or "")
                link = (item.findtext("link") or "").strip()
                pub = (item.findtext("pubDate") or "").strip()
                src_el = item.find("source")
                source_name = (src_el.text.strip() if src_el is not None and src_el.text else "Google News")
                desc_clean = clean_html_text(item.findtext("description") or "")
                if title and link:
                    results.append({
                        "title": title,
                        "snippet": desc_clean if len(desc_clean) > len(title) else f"{title} ({source_name})",
                        "url": link,
                        "source": source_name,
                        "published": pub,
                        "engine": "google_news",
                    })
        except Exception:
            pass
        return results

    @staticmethod
    def search_wikipedia_vi(query: str, limit: int = 2) -> List[Dict[str, str]]:
        """Fetch authoritative Vietnamese Wikipedia snippets for factual/entity queries."""
        results = []
        try:
            r = _SEARCH_SESSION.get(
                "https://vi.wikipedia.org/w/api.php",
                params={
                    "action": "query",
                    "list": "search",
                    "srsearch": query,
                    "utf8": "",
                    "format": "json",
                    "srlimit": limit,
                },
                headers={"User-Agent": "NexoraAI/2.5 (contact@nexora.ai)"},
                timeout=4,
            )
            if r.status_code != 200:
                return results
            for item in r.json().get("query", {}).get("search", [])[:limit]:
                title = item.get("title", "")
                snippet = clean_html_text(item.get("snippet", ""))
                if title:
                    url = f"https://vi.wikipedia.org/wiki/{urllib.parse.quote(title.replace(' ', '_'))}"
                    results.append({
                        "title": f"{title} — Wikipedia",
                        "snippet": snippet,
                        "url": url,
                        "source": "vi.wikipedia.org",
                        "published": "",
                        "engine": "wikipedia",
                    })
        except Exception:
            pass
        return results

    @staticmethod
    def _fetch_page_excerpt(url: str, max_chars: int = 900) -> str:
        """Fetch clean readable text excerpt from a top web URL for richer factual accuracy."""
        if not url or "news.google.com" in url:
            return ""
        try:
            r = _SEARCH_SESSION.get(
                url,
                headers={"User-Agent": USER_AGENT, "Accept-Language": "vi-VN,vi;q=0.9"},
                timeout=3,
            )
            if r.status_code != 200 or "text/html" not in (r.headers.get("Content-Type") or "").lower():
                return ""
            r.encoding = r.apparent_encoding or "utf-8"
            html_str = r.text[:150000]
            # Extract paragraph text where factual numbers usually live
            paras = re.findall(r"<p[^>]*>([\s\S]*?)</p>", html_str, flags=re.IGNORECASE)
            clean_paras = []
            for p in paras:
                txt = clean_html_text(p)
                if len(txt) >= 35:
                    clean_paras.append(txt)
                if sum(len(x) for x in clean_paras) >= max_chars:
                    break
            joined = " ".join(clean_paras)
            return joined[:max_chars]
        except Exception:
            return ""

    @staticmethod
    def search(query: str, max_results: int = 6, fetch_top_page: bool = True, timeout_sec: float = 6.5) -> List[Dict[str, str]]:
        """Run Google News + Bing Web + Wikipedia in parallel for sub-second live results."""
        clean_q = WebSearchService.clean_query(query)
        if not clean_q:
            return []

        cache_key = f"{clean_q.lower()}|{max_results}|{int(fetch_top_page)}"
        now = time.time()
        cached = _SEARCH_CACHE.get(cache_key)
        if cached and (now - cached[0]) < _SEARCH_CACHE_TTL:
            _SEARCH_CACHE.move_to_end(cache_key)
            return [dict(item) for item in cached[1]]

        bing_res: List[Dict[str, str]] = []
        gnews_res: List[Dict[str, str]] = []
        wiki_res: List[Dict[str, str]] = []

        with ThreadPoolExecutor(max_workers=3) as pool:
            f_bing = pool.submit(WebSearchService.search_bing_web, clean_q, 5)
            f_gnews = pool.submit(WebSearchService.search_google_news, clean_q, 4)
            f_wiki = pool.submit(WebSearchService.search_wikipedia_vi, clean_q, 1)

            for fut, bucket in ((f_bing, "bing"), (f_gnews, "gnews"), (f_wiki, "wiki")):
                try:
                    data = fut.result(timeout=timeout_sec)
                    if bucket == "bing":
                        bing_res = data
                    elif bucket == "gnews":
                        gnews_res = data
                    else:
                        wiki_res = data
                except Exception:
                    pass

        # Interleave Bing Web (rich snippets + direct URLs) & Google News (latest breaking news) + Wikipedia
        combined: List[Dict[str, str]] = []
        seen_titles = set()
        for group in (bing_res[:3], gnews_res[:3], bing_res[3:], wiki_res):
            for item in group:
                key = item["title"].lower()[:50]
                if key not in seen_titles:
                    seen_titles.add(key)
                    combined.append(item)
                if len(combined) >= max_results:
                    break
            if len(combined) >= max_results:
                break

        # Enrich the #1 direct web result with a short page excerpt for exact live figures
        if fetch_top_page and combined:
            for item in combined[:2]:
                if item.get("engine") == "web" and item.get("url"):
                    excerpt = WebSearchService._fetch_page_excerpt(item["url"], max_chars=850)
                    if excerpt and len(excerpt) > len(item.get("snippet", "")):
                        item["excerpt"] = excerpt
                    break

        if combined:
            _SEARCH_CACHE[cache_key] = (now, [dict(item) for item in combined])
            _SEARCH_CACHE.move_to_end(cache_key)
            while len(_SEARCH_CACHE) > _SEARCH_CACHE_MAX:
                _SEARCH_CACHE.popitem(last=False)

        return combined

    @staticmethod
    def build_web_context(query: str, force: bool = False, fast_mode: bool = False) -> Tuple[str, List[Dict[str, Any]]]:
        """Build structured real-time Internet context + clickable citations for LLM grounding."""
        if not WebSearchService.should_search_web(query, force=force):
            return "", []

        results = WebSearchService.search(
            query,
            max_results=4 if fast_mode else 6,
            fetch_top_page=not fast_mode,
            timeout_sec=2.5 if fast_mode else 6.5,
        )
        if not results:
            return "", []

        today_str = datetime.now().strftime("%d/%m/%Y %H:%M")
        lines = [
            f"--- KẾT QUẢ TÌM KIẾM GOOGLE & INTERNET TRỰC TIẾP (Cập nhật lúc {today_str}) ---"
        ]
        citations: List[Dict[str, Any]] = []

        for idx, r in enumerate(results, 1):
            pub_part = f" | Ngày đăng: {r['published']}" if r.get("published") else ""
            body = r.get("excerpt") or r.get("snippet") or r["title"]
            lines.append(
                f"\n[Nguồn Web {idx}: {r['source']}{pub_part}]\n"
                f"Tiêu đề: {r['title']}\n"
                f"Nội dung: {body}\n"
                f"Link: {r['url']}"
            )
            citations.append({
                "source_index": idx,
                "source_type": "web",
                "document_name": r["source"],
                "title": r["title"],
                "url": r["url"],
                "snippet": body[:160] + ("..." if len(body) > 160 else ""),
            })

        lines.append(
            "\n--- HẾT KẾT QUẢ TÌM KIẾM INTERNET ---\n"
            f"Chỉ dẫn bắt buộc: Hôm nay là ngày {today_str}. Hãy dựa TRỰC TIẾP vào dữ liệu thực tế vừa tìm được ở trên "
            "để trả lời thật chính xác, ngắn gọn, rõ ràng bằng tiếng Việt (nêu cụ thể con số, ngày cập nhật và tên nguồn báo/trang web uy tín). "
            "Không bịa số liệu nếu các nguồn trên không đề cập."
        )
        return "\n".join(lines), citations
