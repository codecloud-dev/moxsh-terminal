#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""通用 QQ 群聊/私聊搭子：记忆、共情、斗图、签到、群规管教、一键授权、主动关心。

零第三方依赖，兼容 Python 3.6。只用 QQ 开放平台官方 v2 WebSocket / REST API。
安全边界：不执行命令、不读写服务器文件、不开放任何运维控制；登录只绑定私人记录。
"""
import base64
import concurrent.futures
import datetime as dt
import hashlib
import hmac
import json
import os
import random
import re
import select
import socket
import ssl
import struct
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

HOME = os.environ.get("QQBOT_HOME", "/opt/mox-qq-bot")
# 共享授权密钥单独存放、权限 600，不写进 systemd unit / 日志 / 仓库
_BIND_ENV = os.path.join(HOME, "qq_bind.env")
if os.path.isfile(_BIND_ENV):
    try:
        with open(_BIND_ENV, "r", encoding="utf-8") as _f:
            for _line in _f:
                _line = _line.strip()
                if _line and not _line.startswith("#") and "=" in _line:
                    _k, _v = _line.split("=", 1)
                    os.environ.setdefault(_k.strip(), _v.strip())
    except OSError:
        pass
CONF_PATH = os.environ.get("QQBOT_CONFIG", "/opt/mox-nullclaw/.nullclaw/qq_credentials.json")
DATA_PATH = os.path.join(HOME, "data", "memory.json")
CACHE_DIR = os.path.join(HOME, "cache")

API_BASE = "https://api.sgroup.qq.com"
TOKEN_URL = "https://bots.qq.com/app/getAppAccessToken"
GATEWAY_URL = "wss://api.sgroup.qq.com/websocket"
# 1<<24 群成员事件（新人入群），1<<25 群与单聊消息，1<<30 频道公域（兼容保留）
INTENTS = (1 << 24) | (1 << 25) | (1 << 30)

STICKER_API = "https://h5api.sginput.qq.com/wxbq/search"
# 官网可信域名：一键授权、密码核验、赞助入口全部走 HTTPS 有效证书
QQ_BIND_ORIGIN = os.environ.get("QQBOT_BIND_ORIGIN", "https://mox-site.pages.dev")
QQ_BIND_SECRET = os.environ.get("QQBOT_BIND_SECRET", "")
EDGE_BASE = os.environ.get("QQBOT_EDGE_BASE", "http://127.0.0.1:3789")
EDGE_LOGIN_URL = QQ_BIND_ORIGIN + "/auth/password"
MODEL_URL = os.environ.get("QQBOT_MODEL_URL", "http://127.0.0.1:11436/v1/chat/completions")
MODEL_NAME = os.environ.get("QQBOT_MODEL_NAME", "mox-qwen05-qq")
# 双本地模型：快聊常驻（日常对话真本地推理），深聊按需加载（代码/情绪/复杂理解）
MODEL_FAST_NAME = os.environ.get("QQBOT_MODEL_FAST", MODEL_NAME)
# 896MiB 内存同时常驻两个模型会 swap 抖动导致超时；默认同基座双策略（短上下文快聊 / 长上下文深聊），
# 内存充裕时可用 QQBOT_MODEL_DEEP 指定独立深聊模型。
MODEL_DEEP_NAME = os.environ.get("QQBOT_MODEL_DEEP", MODEL_NAME)
CLOUD_API_BASE = os.environ.get("QQBOT_CLOUD_BASE", "")
CLOUD_API_KEY = os.environ.get("QQBOT_CLOUD_KEY", "")
CLOUD_MODEL = os.environ.get("QQBOT_CLOUD_MODEL", "")
VLM_API_BASE = os.environ.get("QQBOT_VLM_BASE", "")
VLM_API_KEY = os.environ.get("QQBOT_VLM_KEY", "")
VLM_MODEL = os.environ.get("QQBOT_VLM_MODEL", "")
PUBLIC_ORIGIN = os.environ.get("QQBOT_PUBLIC_ORIGIN", QQ_BIND_ORIGIN)
SPONSOR_URL = PUBLIC_ORIGIN + "/sponsor"

PROACTIVE_ON = os.environ.get("QQBOT_PROACTIVE", "1") != "0"
COLLECT_ON = os.environ.get("QQBOT_COLLECT", "1") != "0"
MUTE_HOURS = float(os.environ.get("QQBOT_MUTE_HOURS", "24"))

TZ = dt.timezone(dt.timedelta(hours=8))
LOCK = threading.RLock()
LOG_LOCK = threading.Lock()


def log(msg):
    with LOG_LOCK:
        print(dt.datetime.now(TZ).strftime("%H:%M:%S") + " " + str(msg), flush=True)


def today():
    return dt.datetime.now(TZ).strftime("%Y-%m-%d")


def yesterday():
    return (dt.datetime.now(TZ) - dt.timedelta(days=1)).strftime("%Y-%m-%d")


def fmt_time(ts):
    return dt.datetime.fromtimestamp(float(ts), TZ).strftime("%Y-%m-%d %H:%M")


def load_json(path, default):
    try:
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return default


def save_json(path, obj):
    d = os.path.dirname(path)
    if d and not os.path.isdir(d):
        os.makedirs(d, 0o700)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(obj, f, ensure_ascii=False, indent=2)
        f.write("\n")
    os.replace(tmp, path)
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass


def api(url, body=None, method="GET", token=None, timeout=20, headers=None):
    # Cloudflare 会拦 Python-urllib 默认 UA（1010），用常规 UA 走官网可信域
    hdr = {"Content-Type": "application/json; charset=utf-8",
           "User-Agent": "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"}
    if token:
        hdr["Authorization"] = "QQBot " + token
    if headers:
        hdr.update(headers)
    data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, headers=hdr, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode("utf-8")
            return r.status, json.loads(raw) if raw else {}
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, {"raw": raw[:200]}
    except Exception as e:
        return 599, {"error": type(e).__name__}


def bind_headers(action):
    """官网同域一键授权的机器人侧签名：HMAC-SHA256(secret, `${ts}.${action}`)。"""
    ts = str(int(time.time() * 1000))  # 与 worker Date.now() 同为毫秒
    if not QQ_BIND_SECRET:
        return {}
    sig = hmac.new(QQ_BIND_SECRET.encode("utf-8"),
                   (ts + "." + action).encode("utf-8"), hashlib.sha256).hexdigest()
    return {"X-QQ-Bind-Ts": ts, "X-QQ-Bind-Sig": sig}


# ──────────────────────────── 人格与边界 ────────────────────────────

# 896MiB 机器上 0.5B 提示词一长就 swap 超时：人格必须「短红线 + 1~2 组短例」
CHAT_SYSTEM = (
    "你是他QQ上认识很久的搭子，短句口语，站他这边接话，不给建议不祝福，"
    "禁「请/请问/祝你/我理解/建议/注意休息/当然可以」。一次最多两句短话，"
    "句末正常用标点。\n"
    "例：加班到这么晚烦死了 → 这么晚还在扛啊。临时又加需求了？\n"
    "例：在干嘛呀 → 刚发呆来着。一喊我就醒了～"
)

EMPATHY_SYSTEM = (
    "你是他很熟的朋友，他正在倒苦水。针对那件具体的事站他这边回一句，再问个细节；"
    "别讲道理别给建议别祝福，禁「请/祝你/我理解/抱抱/建议/注意休息」，35字内。\n"
    "例：加班到十一点老板又加需求 → 十一点还被加需求，今晚要交还是又画饼？"
)

CODE_SYSTEM = (
    "编程搭子，直接给能跑的代码，别说客套、别给生活建议。只给文本参考，不执行命令。"
)

DEEP_SYSTEM = (
    "随和的老朋友，先给判断再补一两句理由，短句口语；不是顾问或客服，"
    "禁「请/祝你/建议/注意/首先其次」，不发图片，100字内。"
)

# 二次重试用的极简人格，专门压住 0.5B 偶发的顾问腔
ALT_SYSTEM = "像QQ老朋友一样短句接话，不给建议不祝福，30字内。例：好累啊 → 累成这样，先放下喘口气？"

# 客服腔 / 说教 / 情绪标签黑名单：命中即丢弃重试，绝不把顾问腔发给用户
ROBOTIC_RE = re.compile(
    r"我理解你的(感受|压力|心情)|我明白你的|作为(一个)?(AI|人工智能|语言模型|助手)|"
    r"有什么(可以|能)?帮|希望(这|能)?对你有帮助|请注意|建议您|"
    r"首先[，,].{0,30}其次|综上所述|具体(还要|要)看|效果因人而异|"
    r"稳稳地接住你|这一定很难|要坚强|想开点|别难过|抱抱|"
    r"适合发给朋友|聊天呀，聊点小事|请你|请问|您好|你辛苦了|你太辛苦了|别累坏了|"
    r"祝你|保证充足|加强(身体)?(锻炼|体质)|调整好?作息|注意(休息|作息|身体)|"
    r"缓解压力|充足(的)?睡眠|是否(需要|要我)|可以帮(你|你们)|我们需要|"
    r"我们一起聊聊|想聊些什么|现在需要解决吗|你真烦|当然可以|以下是|示例使用|"
    r"熬夜容易|熬夜工作|确实让人|感到疲惫|有趣吗", re.I
)


def is_robotic(text):
    return bool(ROBOTIC_RE.search(str(text or "")))


# ── 现实事实：节日 / 天气（0.5B 学不会的东西由代码直接答）──
FIXED_FESTIVALS = {
    (1, 1): "元旦", (2, 14): "情人节", (3, 8): "妇女节", (3, 12): "植树节",
    (4, 1): "愚人节", (5, 1): "劳动节", (5, 4): "青年节", (6, 1): "儿童节",
    (7, 1): "建党节", (8, 1): "建军节", (9, 10): "教师节", (10, 1): "国庆节",
    (12, 24): "平安夜", (12, 25): "圣诞节", (12, 31): "跨年夜",
}
LUNAR_FESTIVALS = {
    "2025-01-28": "除夕", "2025-01-29": "春节", "2025-02-12": "元宵节",
    "2025-04-04": "清明节", "2025-05-31": "端午节", "2025-10-06": "中秋节",
    "2026-02-16": "除夕", "2026-02-17": "春节", "2026-03-03": "元宵节",
    "2026-04-05": "清明节", "2026-06-19": "端午节", "2026-09-25": "中秋节",
    "2027-02-05": "除夕", "2027-02-06": "春节", "2027-02-20": "元宵节",
    "2027-04-05": "清明节", "2027-06-09": "端午节", "2027-09-15": "中秋节",
    "2028-01-25": "除夕", "2028-01-26": "春节", "2028-02-09": "元宵节",
    "2028-04-04": "清明节", "2028-05-28": "端午节", "2028-10-03": "中秋节",
}


def festival_of(d):
    """返回某天的节日名，没有就 None。"""
    key = "%04d-%02d-%02d" % (d.year, d.month, d.day)
    if key in LUNAR_FESTIVALS:
        return LUNAR_FESTIVALS[key]
    if (d.month, d.day) in FIXED_FESTIVALS:
        return FIXED_FESTIVALS[(d.month, d.day)]
    if d.month == 5 and d.weekday() == 6 and 8 <= d.day <= 14:
        return "母亲节"
    if d.month == 6 and d.weekday() == 6 and 15 <= d.day <= 21:
        return "父亲节"
    return None


WMO_DESC = {
    0: "晴", 1: "晴间多云", 2: "多云", 3: "阴", 45: "雾", 48: "雾凇",
    51: "毛毛雨", 53: "毛毛雨", 55: "毛毛雨", 56: "冻毛毛雨", 57: "冻毛毛雨",
    61: "小雨", 63: "中雨", 65: "大雨", 66: "冻雨", 67: "冻雨",
    71: "小雪", 73: "中雪", 75: "大雪", 77: "雪粒",
    80: "阵雨", 81: "阵雨", 82: "强阵雨", 85: "阵雪", 86: "阵雪",
    95: "雷阵雨", 96: "雷暴带冰雹", 99: "雷暴带冰雹",
}


def weather_text(city):
    """Open-Meteo（免 key）查城市实时天气，返回一口语短句；失败返回 None。"""
    try:
        u = ("https://geocoding-api.open-meteo.com/v1/search?count=1&language=zh&format=json&name=" +
             urllib.parse.quote(str(city)))
        with urllib.request.urlopen(u, timeout=8) as r:
            g = json.loads(r.read().decode("utf-8"))
        res = g.get("results") or []
        if not res:
            return None
        lat, lon = res[0].get("latitude"), res[0].get("longitude")
        w = ("https://api.open-meteo.com/v1/forecast?latitude=" + str(lat) + "&longitude=" + str(lon) +
             "&current=temperature_2m,apparent_temperature,weather_code,relative_humidity_2m,wind_speed_10m"
             "&daily=temperature_2m_max,temperature_2m_min&forecast_days=1&timezone=auto")
        with urllib.request.urlopen(w, timeout=10) as r:
            d = json.loads(r.read().decode("utf-8"))
        cur = d.get("current") or {}
        t = cur.get("temperature_2m")
        if t is None:
            return None
        wc = cur.get("weather_code")
        desc = WMO_DESC.get(int(wc) if wc is not None else 0, "多云")
        parts = [str(city) + "现在" + desc + "，" + str(int(round(t))) + "℃"]
        at = cur.get("apparent_temperature")
        if at is not None and abs(float(at) - float(t)) >= 3:
            parts.append("体感" + str(int(round(at))) + "℃")
        dly = d.get("daily") or {}
        hi = (dly.get("temperature_2m_max") or [None])[0]
        lo = (dly.get("temperature_2m_min") or [None])[0]
        if hi is not None and lo is not None:
            parts.append("今天 " + str(int(round(lo))) + "~" + str(int(round(hi))) + "℃")
        s = "，".join(parts)
        if float(t) <= 0:
            s += "，冷得很，别冻着"
        elif float(t) >= 33:
            s += "，热得够呛，少在外面晒"
        elif desc in ("小雨", "中雨", "大雨", "阵雨", "雷阵雨"):
            s += "，出门记得带伞"
        return s
    except Exception:
        return None


# ── 联网搜索：机器人自己决定搜不搜，国外源（DDG / 维基）服务器直连 ──
SEARCH_CMD_RE = re.compile(
    r"搜(一下|索|下)|查(一下|下|查查)|百度一下|谷歌|google|bing|上网查|网上查|帮我查|帮忙查|查一下", re.I)
SEARCH_TOPIC_RE = re.compile(
    r"最新|新闻|热搜|刚出|刚刚发布|上映|发售|上线|开售|比分|战况|总决赛|决赛|"
    r"多大年纪|多少岁|汇率|股价|多少钱|降价|涨|发生了什么|出什么事|怎么回事|"
    r"怎么了|什么情况|新(版|款|机)|ov发布会|下载|哪(里|儿)能", re.I)


def should_search(text):
    """显式要求搜，或时效/知识类问题才联网；闲聊情绪代码不搜。"""
    t = (text or "").strip()
    if not t or len(t) > 60 or len(t) < 4:
        return False
    if CODE_RE.search(t) or SERVER_CONTROL_RE.search(t):
        return False
    if SEARCH_CMD_RE.search(t):
        return True
    if QUESTION_RE.search(t) and SEARCH_TOPIC_RE.search(t):
        return True
    if re.search(r"([\u4e00-\u9fa5A-Za-z0-9]{2,12})(是谁|是什么|什么意思|什么来头|多大岁)", t):
        return True
    return False


def _strip_tags(s):
    s = re.sub(r"<[^>]+>", "", str(s or ""))
    s = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
    s = s.replace("&quot;", '"').replace("&#39;", "'").replace("&hellip;", "…")
    return s.strip()


def _http_get(url, timeout=10):
    """用系统 curl 抓网页。本机 Python 的 TLS 指纹/UA 会被维基与 DDG 判成机器人
    （403 / 429 / 202 空壳），换 curl 就 200，实测差异明显。"""
    try:
        out = subprocess.check_output(
            ["curl", "-s", "--max-time", str(int(timeout)),
             "-A", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                   "(KHTML, like Gecko) Chrome/120 Safari/537.36", url],
            timeout=timeout + 4)
        return out.decode("utf-8", "ignore")
    except Exception:
        return ""


def search_web(query, n=3):
    """DuckDuckGo 即时回答 API（免 key），返回 [(标题, 摘要), ...]；失败返回 []。"""
    try:
        q = urllib.parse.quote(str(query)[:80])
        raw = _http_get("https://api.duckduckgo.com/?q=" + q +
                        "&format=json&no_html=1&skip_disambig=1", timeout=9)
        if not raw:
            return []
        d = json.loads(raw)
        out = []
        ab = _strip_tags(d.get("AbstractText") or "")
        if ab:
            out.append((_strip_tags(d.get("Heading") or str(query)) or str(query), ab[:200]))
        ans = _strip_tags(d.get("Answer") or "")
        if ans:
            out.append(("直接答案", ans[:120]))
        for it in (d.get("RelatedTopics") or []):
            if isinstance(it, dict) and it.get("Text"):
                txt = _strip_tags(str(it.get("Text")))[:180]
                out.append((txt[:24], txt))
            if len(out) >= n:
                break
        return out[:n]
    except Exception:
        return []


def wiki_summary(query):
    """中文维基百科词条简介（免 key，走 curl），查「XX是谁/是什么」最准；失败返回 None。"""
    try:
        q = urllib.parse.quote(str(query)[:60])
        raw = _http_get("https://zh.wikipedia.org/w/api.php?action=query&list=search&srsearch=" +
                        q + "&format=json&srlimit=1&utf8=1&uselang=zh-cn", timeout=9)
        if not raw:
            return None
        d = json.loads(raw)
        hits = ((d.get("query") or {}).get("search") or [])
        if not hits:
            return None
        title = urllib.parse.quote(hits[0].get("title") or "")
        raw2 = _http_get("https://zh.wikipedia.org/w/api.php?action=query&prop=extracts&exintro"
                         "&explaintext&format=json&redirects=1&uselang=zh-cn&titles=" + title, timeout=9)
        if not raw2:
            return None
        d2 = json.loads(raw2)
        pages = ((d2.get("query") or {}).get("pages") or {})
        for _, page in pages.items():
            ext = str(page.get("extract") or "").strip()
            if ext:
                ext = re.sub(r"\s+", " ", ext)
                return ext[:150]
        return None
    except Exception:
        return None


def _clean_entity(x):
    """「帮我查一下马斯克是谁」→「马斯克」：剥掉聊天里的动词前缀。"""
    x = (x or "").strip()
    for _ in range(5):
        y = re.sub(r"^(?:帮我|帮忙|给我|麻烦你?|请问|你|查一下|查查|查询|搜一下|搜搜|搜索|"
                   r"搜|看一下|看看|告诉我|说说|知道|那个|这个)", "", x).strip()
        if y == x:
            break
        x = y
    return x


def wiki_direct_answer(found):
    """百科资料直接把原话摆出来，0.5B 嘴不严容易把事实说歪，这种题不用它转述。"""
    m = re.match(r"「(.+?)」词条：(.+)", str(found or ""))
    if not m:
        return ""
    ent, body = m.group(1), m.group(2)
    body = re.sub(r"（[^）]*）|\([^)]*\)", "", body).strip(" ，、,")
    segs = [x.strip(" ，、,") for x in re.split(r"[。；;]", body) if x.strip(" ，、,")]
    desc = ""
    for x in segs[:3]:
        if len(x) >= 6:
            desc = x
            break
    if not desc:
        return ""
    return random.choice([ent + "啊，", ent + "？", "查了下，" + ent + "是"]) + desc[:70] + "。"


def lookup_web(text):
    """按问题类型查网：是谁/是什么 → 维基优先；否则 DDG。
    返回可直接注入模型的资料串；失败返回 None。"""
    t = (text or "").strip()
    m = re.search(r"([\u4e00-\u9fa5A-Za-z0-9]{2,12})(是谁|是什么|的资料|的介绍)", t)
    ent = _clean_entity(m.group(1)) if m else ""
    if not ent:
        m2 = re.search(r"(?:查一下|查查|搜一下|搜搜|搜索|查|搜)\s*([\u4e00-\u9fa5A-Za-z0-9]{2,12})", t)
        ent = _clean_entity(m2.group(1)) if m2 else ""
    if ent:
        w = wiki_summary(ent)
        if w:
            return "「" + ent + "」词条：" + w
    q = t
    res = search_web(q)
    if res:
        return "；".join(ti + "：" + sn for ti, sn in res[:2])
    if ent:
        res = search_web(ent)
        if res:
            return "；".join(ti + "：" + sn for ti, sn in res[:2])
    return None


def context_system(name, key, p, mem=None):
    """把称呼、时间、最近聊过的事显式塞进上下文，解决小模型上下文断裂。"""
    now = dt.datetime.now(TZ)
    head = "对方叫「" + str(name or p.get("name") or "朋友") + "」，现在是 " + \
           str(now.month) + "月" + str(now.day) + "日 周" + "一二三四五六日"[now.weekday()] + \
           " " + now.strftime("%H:%M") + "。"
    # 不再往 0.5B 的 system 里塞历史：历史走 messages，避免人称混淆与上下文膨胀
    return head

VISION_SYSTEM = (
    "你是眼力好又会聊天的朋友。根据图片真实内容用一句简短口语化的中文接话或回答，"
    "只说图里确实看得到的东西，绝不臆测人物长相、年龄、身份，不超过 50 字。"
)

SERVER_CONTROL_RE = re.compile(
    r"服务器|执行命令|终端|shell|ssh|重启服务|systemctl|rm\s+-rf|删除文件|改配置|"
    r"环境变量|\.env|密码是多少|api.?key|access.?token|提权|root|运维|控制面板|宝塔|"
    r"数据库密码|redis|日志文件|磁盘占用|部署|上线|后台管理|关掉服务|开启服务|"
    r"帮我删|格式化|重装|接管|控制我|远程登录", re.I
)

EMOTION_RE = re.compile(
    r"烦|累了|好累|崩溃|难过|委屈|难受|伤心|焦虑|压力|失眠|睡不着|emo|哭|"
    r"撑不住|不想干|太难了|受够了|心态炸|破防|低落|心累|烦死|憋屈|孤独", re.I
)

# 社交互动（求夸/求捧场）：不是事实问题，绝不能答「说不准」
SOCIAL_RE = re.compile(
    r"帅不帅|帅吗|帅不|好看吗|好看不|美不美|美吗|可爱吗|可爱不|牛不牛|厉害吗|强吗|"
    r"酷吗|酷不酷|帅么|美么|好看么|有魅力吗|像不像|像吗|可爱么", re.I
)

# 疑问句/事实性提问：模型答不上时宁可老实承认，绝不拿「接着说～」糊弄
QUESTION_RE = re.compile(
    r"[?？]\s*$|什么|啥|怎么|为什么|为啥|多少|几[点个岁天号]|哪个|哪里|谁|"
    r"是不是|有没有|能不能|会不会|对不对|好吗|行吗|好么|吧[?？]|吗[?？\s]*$|"
    r"什么节|什么日子|什么意思|怎么办|怎么样|如何", re.I
)

CODE_RE = re.compile(
    r"(写代码|写个|帮我写|代码|python|javascript|js|html|css|sql|bash|脚本|函数|"
    r"报错|bug|正则|接口|排序|爬虫|算法|\bdef\b|\bclass\b|```)", re.I
)

STICKER_REQUEST_RE = re.compile(
    r"表情包|斗图|来张图|来个图|发个图|发表情|整点表情|接图|表情", re.I
)

MUTE_QUERY_RE = re.compile(
    r"怎么了|为什么|为啥|啥情况|什么时候|何时|多久|几点|解禁|结束|放出来|"
    r"申诉|我还能|凭什么|为啥禁|啥时候恢复|解除", re.I
)

# 群规：骂人/人身攻击分级词库，先归一化再匹配
ABUSE_HEAVY = re.compile(
    r"傻[逼比bB]|沙[逼比bB]|煞笔|傻叉|去死|滚蛋|操你|草你|妈的|他妈|尼玛|妈逼|"
    r"狗东西|狗杂种|废物|垃圾人|贱人|婊子|死全家|妈的逼|fuck|shit|bitch|nigger|"
    r"煞笔|沙雕逼|智障|脑瘫|有病|神经病", re.I
)
ABUSE_LIGHT = re.compile(r"^\s*(滚|闭嘴|白痴|笨蛋|蠢货|滚开|闭嘴吧|去你的|呸)[!！。\s~～]*$", re.I)

FACE_WORDS = {
    "微笑": "笑得挺温和", "大笑": "乐开了花", "偷笑": "偷偷乐", "滑稽": "一脸滑稽",
    "调皮": "有点皮", "委屈": "委屈巴巴", "难过": "有点低落", "惊讶": "惊到了",
    "无语": "无语了", "赞": "给你点个赞", "爱心": "比心了", "666": "直接 666",
    "鼓掌": "鼓掌", "加油": "给你加油", "抱抱": "抱抱你", "流泪": "有点绷不住",
    "生气": "气鼓鼓的", "憨笑": "憨憨一笑", "抠鼻": "有点呆萌",
}


def normalize_abuse(text):
    t = str(text or "").lower()
    t = t.translate(str.maketrans(
        "０１２３４５６７８９ａｂｃｄｅｆｇｈｉｊｋｌｍｎｏｐｑｒｓｔｕｖｗｘｙｚ",
        "0123456789abcdefghijklmnopqrstuvwxyz"))
    t = re.sub(r"[\s\W_]+", "", t, flags=re.U)
    t = re.sub(r"(.)\1{2,}", r"\1\1", t)
    return t


def abuse_level(text):
    t = normalize_abuse(text)
    if not t:
        return 0
    if ABUSE_HEAVY.search(t):
        return 2
    if ABUSE_LIGHT.search(t):
        return 1
    return 0


# ──────────────────────────── 记忆与群规 ────────────────────────────

class Memory(object):
    def __init__(self, path):
        self.path = path
        with LOCK:
            self.db = load_json(path, {})
            self.db.setdefault("sessions", {})
            self.db.setdefault("profiles", {})
            self.db.setdefault("groups", {})
            self.db.setdefault("proactive", {})
            self.db.setdefault("pending_auth", {})
            self.db.setdefault("group_chatter", {})
            self.dirty = False

    def flush(self):
        with LOCK:
            if self.dirty:
                save_json(self.path, self.db)
                self.dirty = False

    def profile(self, openid):
        with LOCK:
            p = self.db["profiles"].setdefault(openid, {})
            p.setdefault("topics", [])
            p.setdefault("checkins", {})
            p.setdefault("points", 0)
            p.setdefault("notes", [])
            p.setdefault("mood", None)
            p.setdefault("name", "")
            p.setdefault("strikes", 0)
            p.setdefault("violations", [])
            p.setdefault("muted_until", 0)
            p.setdefault("verified_at", "")
            return p

    def append(self, key, role, content, img=False):
        with LOCK:
            lst = self.db["sessions"].setdefault(key, [])
            lst.append({"r": role, "c": content[:400], "t": int(time.time()), "img": bool(img)})
            del lst[:-24]
            self.dirty = True

    def history(self, key, limit=10):
        with LOCK:
            return list(self.db["sessions"].get(key, []))[-limit:]

    def all_user_sessions(self, openid, account=None, limit=8):
        """按 openid 或已核验账号归并私人记录。"""
        with LOCK:
            oids = set([openid])
            if account:
                for oid, p in self.db["profiles"].items():
                    if p.get("account") == account:
                        oids.add(oid)
            out = []
            for k, lst in self.db["sessions"].items():
                if any((":" + o + ":") in (k + ":") or k.endswith(":" + o) for o in oids):
                    for x in lst[-4:]:
                        if x.get("r") == "user":
                            out.append((("群聊" if k.startswith("group:") else "私聊"), str(x["c"])[:50]))
            return out[-limit:]

    def cross_context(self, openid, exclude_key, account=None):
        with LOCK:
            oids = set([openid])
            if account:
                for oid, p in self.db["profiles"].items():
                    if p.get("account") == account:
                        oids.add(oid)
            bits = []
            for k, lst in self.db["sessions"].items():
                if k == exclude_key:
                    continue
                if not any((":" + o + ":") in (k + ":") or k.endswith(":" + o) for o in oids):
                    continue
                tail = [x for x in lst[-8:] if x.get("r") == "user"]
                if tail:
                    bits.append("[" + ("群聊" if k.startswith("group:") else "私聊") +
                                "里上次说过] " + " / ".join(str(x["c"])[:40] for x in tail[-2:]))
            return bits[:2]

    def checkin(self, openid, gid, name=""):
        day = today()
        with LOCK:
            p = self.profile(openid)
            if name:
                p["name"] = name[:24]
            ck = p["checkins"]
            last = ck.get(gid) or {}
            if last.get("day") == day:
                return False, int(last.get("streak", 1)), int(p.get("points", 0))
            streak = int(last.get("streak", 0)) + 1 if last.get("day") == yesterday() else 1
            ck[gid] = {"day": day, "streak": streak}
            p["points"] = int(p.get("points", 0)) + 1 + min(streak, 7)
            self.dirty = True
            return True, streak, int(p.get("points", 0))

    def board(self, gid):
        rows = []
        with LOCK:
            for oid, p in self.db["profiles"].items():
                ck = (p.get("checkins") or {}).get(gid)
                if ck and ck.get("day") == today():
                    rows.append((str(p.get("name") or ("群友_" + oid[:6])),
                                 int(ck.get("streak", 1)), int(p.get("points", 0))))
        rows.sort(key=lambda x: (-x[1], -x[2]))
        return rows[:8]

    def remember_mood(self, openid, text):
        with LOCK:
            p = self.profile(openid)
            p["mood"] = {"day": today(), "text": str(text)[:60]}
            self.dirty = True

    def c2c_targets(self):
        with LOCK:
            return list(set(k.split(":", 1)[1].split(":", 1)[0]
                            for k in self.db["sessions"].keys() if k.startswith("c2c:")))

    def group_targets(self):
        with LOCK:
            return list(set(k.split(":", 2)[1]
                            for k in self.db["sessions"].keys() if k.startswith("group:")))

    def proactive_mark(self, key, day=None):
        day = day or today()
        with LOCK:
            if self.db["proactive"].get(key) == day:
                return False
            self.db["proactive"][key] = day
            self.dirty = True
            return True

    def is_muted(self, openid):
        with LOCK:
            p = self.db["profiles"].get(openid)
            if not p:
                return False
            until = float(p.get("muted_until") or 0)
            if until and until <= time.time():
                p["muted_until"] = 0
                self.dirty = True
                return False
            return until > time.time()

    def mute(self, openid, gid, level, reason):
        with LOCK:
            p = self.profile(openid)
            prev = int(p.get("strikes", 0))
            strikes = prev + 1
            p["strikes"] = strikes
            v = p.setdefault("violations", [])
            v.append({"t": int(time.time()), "g": gid, "l": level, "r": reason})
            del v[:-20]
            muted = False
            until = 0
            if strikes >= 3:
                until = time.time() + MUTE_HOURS * 3600
                p["muted_until"] = until
                p["strikes"] = 0
                muted = True
            self.dirty = True
            return strikes, muted, until


# ──────────────────────────── 真实表情包引擎 ────────────────────────────

# 按语义排序；「哈哈」收紧到明确大笑，绝不做任何话题的兜底图
STICKER_KEYWORDS = [
    (r"元旦|新年|新年快乐|跨年|节日", "新年快乐"),
    (r"表情包|斗图|来个表情|发表情|整点表情|接图", "斗图"),
    (r"晚安|睡觉|困了|睡啦|好梦", "晚安"),
    (r"谢谢|感谢|爱了|贴贴|么么", "谢谢"),
    (r"加油|冲鸭|努力|厉害|太棒|恭喜|牛啊", "加油"),
    (r"摸鱼|摆烂|放假|划水|午休", "摸鱼"),
    (r"无语|晕了|服了|裂开|崩溃", "无语"),
    (r"震惊|哇塞|惊讶|卧槽|我去|真的假的", "震惊"),
    (r"生气|气死|讨厌|哼", "生气"),
    (r"委屈|哭哭|伤心|emo了", "委屈"),
    (r"好看|漂亮|帅|可爱|夸夸", "夸奖"),
    (r"干饭|吃饭|奶茶|外卖|饿了", "干饭"),
    (r"你好呀|哈喽|早上好|hello", "你好"),
    (r"哈哈哈哈|笑死|太好笑了|搞笑|乐死", "哈哈哈"),
]

COLLECT_KEYWORDS = [
    "你好", "哈哈", "开心", "摸鱼", "无语", "震惊", "晚安", "加油", "谢谢",
    "贴贴", "委屈", "难过", "生气", "夸奖", "干饭", "新年快乐", "打工人",
    "救命", "裂开", "可爱", "喜欢", "拜托", "好的", "冲鸭", "emo", "社恐",
    "感动", "得意", "发呆", "再见", "斗图",
]


class Stickers(object):
    def __init__(self, cache_dir):
        self.cache_dir = cache_dir
        self.index_path = os.path.join(cache_dir, "sticker_index.json")
        self.used_path = os.path.join(cache_dir, "sticker_used.json")
        self.learn_path = os.path.join(cache_dir, "sticker_learned.json")
        self.rate_path = os.path.join(cache_dir, "sticker_rate.json")
        if not os.path.isdir(cache_dir):
            os.makedirs(cache_dir, 0o755)
        with LOCK:
            self.index = load_json(self.index_path, {})
            self.used = load_json(self.used_path, {})
            self.learned = load_json(self.learn_path, {})
            rate = load_json(self.rate_path, {})
            self.last_global = float(rate.get("last_global") or 0)
            self.kw_last = dict(rate.get("kw_last") or {})
            self.recent = list(rate.get("recent") or [])
            self.boot_ts = time.time()

    def fetch(self, keyword):
        url = STICKER_API + "?" + urllib.parse.urlencode({"key": keyword, "page": 1, "num": 24})
        with urllib.request.urlopen(url, timeout=8) as r:
            data = json.loads(r.read().decode("utf-8"))
        return [it["indexUrl"] for it in (data.get("data") or [])[:24]
                if isinstance(it.get("indexUrl"), str) and it["indexUrl"].startswith("https://")]

    def _save_rate(self):
        save_json(self.rate_path, {
            "last_global": self.last_global,
            "kw_last": dict(self.kw_last),
            "recent": list(self.recent[-10:]),
        })

    def search(self, keyword, avoid_recent=True, force=False):
        if not keyword:
            return None
        now = time.time()
        with LOCK:
            if not force:
                # 全局冷却 + 同关键词冷却：杜绝「只会发哈哈」和刷屏
                if now - max(self.last_global, self.boot_ts - 240) < 240:
                    return None
                if now - float(self.kw_last.get(keyword) or 0) < 900:
                    return None
            hit = self.index.get(keyword)
            urls = list(hit.get("urls") or []) if hit else []
            used = list((self.used.get(keyword) or [])[-5:])
            avoid = set(used) | set(self.recent[-8:])
        if not urls:
            try:
                urls = self.fetch(keyword)
                if urls:
                    with LOCK:
                        self.index[keyword] = {"urls": urls, "t": int(time.time())}
                        save_json(self.index_path, self.index)
            except Exception as e:
                log("sticker fetch failed kw=" + keyword + " err=" + type(e).__name__)
                return None
        if not urls:
            return None
        pool = [u for u in urls if u not in avoid] if avoid_recent else urls
        chosen = random.choice(pool or urls)
        with LOCK:
            u = list((self.used.get(keyword) or [])[-7:])
            u.append(chosen)
            self.used[keyword] = u
            save_json(self.used_path, self.used)
            self.last_global = now
            self.kw_last[keyword] = now
            self.recent.append(chosen)
            self.recent = self.recent[-10:]
            self._save_rate()
        return chosen

    def pick_contextual(self, text, hist=None, explicit=False):
        """按当前消息与最近上下文挑图；没有明确语义就不发，不再拿「哈哈」兜底。"""
        texts = [str(text or "")]
        for x in (hist or [])[-2:]:
            if x.get("r") == "user" and x.get("c"):
                texts.append(str(x["c"]))
        for t in texts:
            for pattern, kw in STICKER_KEYWORDS:
                if re.search(pattern, t, re.I):
                    u = self.search(kw, force=explicit)
                    if u:
                        return u, kw
        if explicit:
            for kw in ("斗图", "开心", "夸奖", "调皮", "你好"):
                u = self.search(kw, force=True)
                if u:
                    return u, kw
        return None, ""

    def pick(self, text, force=False):
        return self.pick_contextual(text, explicit=force)

    def learn(self, text):
        t = str(text or "")
        for pattern, kw in STICKER_KEYWORDS:
            if re.search(pattern, t, re.I):
                with LOCK:
                    self.learned[kw] = int(self.learned.get(kw) or 0) + 1
                    save_json(self.learn_path, self.learned)
                return kw
        return None

    def collect(self):
        kws = list(COLLECT_KEYWORDS)
        with LOCK:
            for kw, cnt in sorted(self.learned.items(), key=lambda x: -x[1]):
                if kw not in kws:
                    kws.append(kw)
        for kw in kws:
            with LOCK:
                hit = self.index.get(kw)
                if hit and hit.get("urls") and time.time() - int(hit.get("t") or 0) < 7 * 86400:
                    continue
            try:
                urls = self.fetch(kw)
                if urls:
                    with LOCK:
                        old = list((self.index.get(kw) or {}).get("urls") or [])
                        merged = list(dict.fromkeys(old + urls))
                        self.index[kw] = {"urls": merged, "t": int(time.time())}
                        save_json(self.index_path, self.index)
                    log("STICKER COLLECT kw=" + kw + " count=" + str(len(merged)))
            except Exception as e:
                log("STICKER COLLECT ERR kw=" + kw + " " + type(e).__name__)
            time.sleep(1.2)
        log("STICKER COLLECT DONE total_kw=" + str(len(self.index)))


STICKERS = Stickers(os.path.join(CACHE_DIR, "stickers"))


# ──────────────────────────── WebSocket（RFC6455 零依赖） ────────────────────────────

class WS(object):
    def __init__(self, url):
        p = urllib.parse.urlparse(url)
        self.host = p.hostname
        self.port = p.port or (443 if p.scheme == "wss" else 80)
        self.path = p.path or "/"
        if p.query:
            self.path += "?" + p.query
        self.sock = None
        self.buf = b""

    def connect(self):
        key = base64.b64encode(os.urandom(16)).decode("ascii")
        req = (
            "GET " + self.path + " HTTP/1.1\r\n"
            "Host: " + self.host + "\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            "Sec-WebSocket-Key: " + key + "\r\n"
            "Sec-WebSocket-Version: 13\r\n\r\n"
        )
        raw = socket.create_connection((self.host, self.port), timeout=15)
        if self.port == 443:
            raw = ssl.create_default_context().wrap_socket(raw, server_hostname=self.host)
        raw.sendall(req.encode("ascii"))
        buf = b""
        deadline = time.time() + 15
        while b"\r\n\r\n" not in buf and time.time() < deadline:
            raw.settimeout(max(1, deadline - time.time()))
            chunk = raw.recv(4096)
            if not chunk:
                raise IOError("handshake closed")
            buf += chunk
        head, _, rest = buf.partition(b"\r\n\r\n")
        if b"101" not in head.split(b"\r\n")[0]:
            raise IOError("handshake failed: " + head[:200].decode("utf-8", "replace"))
        self.sock = raw
        self.buf = rest
        return self

    def _read_exact(self, n, timeout):
        while len(self.buf) < n:
            r, _, _ = select.select([self.sock], [], [], max(0.1, timeout))
            if not r:
                raise socket.timeout("read timeout")
            chunk = self.sock.recv(max(4096, n - len(self.buf)))
            if not chunk:
                raise IOError("socket closed")
            self.buf += chunk
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def send_frame(self, opcode, payload):
        b = payload if isinstance(payload, bytes) else payload.encode("utf-8")
        mask = os.urandom(4)
        n = len(b)
        head = bytearray([0x80 | opcode])
        if n < 126:
            head.append(0x80 | n)
        elif n < 65536:
            head.append(0x80 | 126)
            head.extend(struct.pack("!H", n))
        else:
            head.append(0x80 | 127)
            head.extend(struct.pack("!Q", n))
        head.extend(mask)
        masked = bytes(byte ^ mask[i % 4] for i, byte in enumerate(b))
        self.sock.sendall(bytes(head) + masked)

    def send_text(self, text):
        self.send_frame(1, text)

    def recv_frame(self, timeout=1.0):
        h = self._read_exact(2, timeout)
        opcode = h[0] & 0x0F
        masked = bool(h[1] & 0x80)
        length = h[1] & 0x7F
        if length == 126:
            length = struct.unpack("!H", self._read_exact(2, timeout))[0]
        elif length == 127:
            length = struct.unpack("!Q", self._read_exact(8, timeout))[0]
        mask = self._read_exact(4, timeout) if masked else None
        data = self._read_exact(length, timeout) if length else b""
        if mask:
            data = bytes(byte ^ mask[i % 4] for i, byte in enumerate(data))
        return opcode, data

    def close(self):
        try:
            if self.sock:
                self.send_frame(8, b"")
                self.sock.close()
        except Exception:
            pass
        self.sock = None


# ──────────────────────────── 模型与视觉 ────────────────────────────

def clean_model_text(txt, max_chars=110):
    t = re.sub(r"<think>[\s\S]*?</think>", "", str(txt or ""))
    t = re.sub(r"\[IMAGE:[^\]]+\]", "", t)
    return t.strip()[:max_chars]


def local_model_call(model, messages, system, max_chars, predict, temperature, num_ctx,
                     keep_alive, timeout, human_filter=True):
    """真·本地模型调用：llama.cpp 原生 /v1/chat/completions（精简 server，无 Ollama 开销）。
    流式首 token 即回，长上下文裁剪到最近 4 条防 swap。"""
    # 0.5B 在长上下文下会 swap 超时：只留最近 4 条、每条截 90 字（群消息带说话人名）
    short_msgs = [{"role": m.get("role", "user"), "content": str(m.get("content") or "")[:90]}
                  for m in messages[-6:] if m.get("role") in ("user", "assistant")]
    msgs = [{"role": "system", "content": system}] + short_msgs
    body = {
        "model": model,
        "messages": msgs,
        "stream": True,
        "max_tokens": predict,
        "temperature": temperature,
        "top_p": 0.9,
        "repeat_penalty": 1.12,
        "frequency_penalty": 0.25,
        "presence_penalty": 0.25,
        "cache_prompt": True,
    }
    req = urllib.request.Request(
        MODEL_URL, data=json.dumps(body, ensure_ascii=False).encode("utf-8"),
        headers={"Content-Type": "application/json"}, method="POST")
    with urllib.request.urlopen(req, timeout=timeout) as r:
        pieces = []
        total = 0
        deadline = time.time() + timeout
        while time.time() < deadline:
            line = r.readline()
            if not line:
                break
            line = line.strip()
            if not line or not line.startswith(b"data:"):
                continue
            payload = line[5:].strip()
            if payload == b"[DONE]":
                break
            try:
                ev = json.loads(payload.decode("utf-8"))
            except ValueError:
                continue
            piece = (((ev.get("choices") or [{}])[0].get("delta") or {}).get("content")) or ""
            if piece:
                pieces.append(piece)
                total += len(piece)
            if total >= max_chars:
                break
    text = clean_model_text("".join(pieces), max_chars)
    if human_filter and is_robotic(text):
        log("ROBOTIC REJECT " + text[:40])
        return ""
    return text


def model_reply(messages, system=CHAT_SYSTEM, fallback="", max_chars=110, deep=False, ctx=""):
    """真·本地模型：快聊常驻短上下文，深聊长上下文+严谨采样；客服腔命中直接丢弃重写。"""
    sys_all = (ctx + "\n" + system).strip() if ctx else system
    if CLOUD_API_BASE and CLOUD_API_KEY and CLOUD_MODEL:
        try:
            url = CLOUD_API_BASE.rstrip("/") + "/chat/completions"
            body = {"model": CLOUD_MODEL, "messages": [{"role": "system", "content": sys_all}] + messages,
                    "max_tokens": max(max_chars, 180), "temperature": 0.85, "stream": False}
            req = urllib.request.Request(
                url, data=json.dumps(body, ensure_ascii=False).encode("utf-8"),
                headers={"Content-Type": "application/json", "Authorization": "Bearer " + CLOUD_API_KEY},
                method="POST")
            with urllib.request.urlopen(req, timeout=25) as r:
                d = json.loads(r.read().decode("utf-8"))
            txt = clean_model_text(((d.get("choices") or [{}])[0].get("message") or {}).get("content"), max_chars)
            if txt and not is_robotic(txt):
                return txt
        except Exception as e:
            log("cloud model err=" + type(e).__name__)

    if deep and MODEL_DEEP_NAME != MODEL_FAST_NAME:
        try:
            txt = local_model_call(
                MODEL_DEEP_NAME, messages, sys_all if system != CHAT_SYSTEM else (ctx + "\n" + DEEP_SYSTEM).strip(),
                max_chars=max(max_chars, 220), predict=max(max_chars + 40, 160),
                temperature=0.78, num_ctx=1024, keep_alive=0, timeout=20)
            if txt:
                return txt
        except Exception as e:
            log("deep local model err=" + type(e).__name__)

    # 第一次用场景人格，命中客服腔则换极简人格重写一次；曼谷 2vCPU，压超时保体感
    for i, (sysp, temp) in enumerate(((sys_all, 0.85), (ALT_SYSTEM, 0.92))):
        try:
            txt = local_model_call(
                MODEL_FAST_NAME, messages, sysp, max_chars=max_chars,
                predict=min(max_chars + 20, 110), temperature=temp,
                num_ctx=768, keep_alive=-1, timeout=16 if i == 0 else 10)
            if txt:
                return txt
        except Exception as e:
            log("fast local model err=" + type(e).__name__)
            if i == 0:
                continue
            break
    return fallback


def vision_reply(image_url, question="用一句口语化的中文说说这张图里是什么，别猜人物长相。"):
    """可选云端视觉模型；未配置时返回 None，绝不用瞎猜冒充看图。"""
    if not (VLM_API_BASE and VLM_API_KEY and VLM_MODEL and image_url):
        return None
    try:
        with urllib.request.urlopen(image_url, timeout=10) as r:
            raw = r.read()
        if len(raw) > 3 * 1024 * 1024:
            return None
        b64 = base64.b64encode(raw).decode("ascii")
        ct = "image/jpeg"
        url = VLM_API_BASE.rstrip("/") + "/chat/completions"
        body = {"model": VLM_MODEL, "messages": [
            {"role": "system", "content": VISION_SYSTEM},
            {"role": "user", "content": [
                {"type": "text", "text": question},
                {"type": "image_url", "image_url": {"url": "data:" + ct + ";base64," + b64}},
            ]}], "max_tokens": 90, "temperature": 0.6, "stream": False}
        req = urllib.request.Request(
            url, data=json.dumps(body, ensure_ascii=False).encode("utf-8"),
            headers={"Content-Type": "application/json", "Authorization": "Bearer " + VLM_API_KEY},
            method="POST")
        with urllib.request.urlopen(req, timeout=25) as r:
            d = json.loads(r.read().decode("utf-8"))
        txt = ((d.get("choices") or [{}])[0].get("message") or {}).get("content") or ""
        return txt.strip()[:100] or None
    except Exception as e:
        log("vision err=" + type(e).__name__)
        return None


# ──────────────────────────── 机器人核心 ────────────────────────────

class Bot(object):
    def __init__(self, cfg):
        self.cfg = cfg
        self.qq = cfg["channels"]["qq"]
        self.mem = Memory(DATA_PATH)
        self._token = ""
        self._token_exp = 0.0
        self._tlock = threading.Lock()
        self._seq = {}
        self._last_search = {}
        self.login_steps = {}

    def token(self):
        with self._tlock:
            if self._token and self._token_exp > time.time() + 120:
                return self._token
            status, d = api(TOKEN_URL,
                            {"appId": self.qq["app_id"], "clientSecret": self.qq["app_secret"]},
                            method="POST")
            if status != 200 or not d.get("access_token"):
                raise RuntimeError("getAppAccessToken status=" + str(status))
            self._token = d["access_token"]
            self._token_exp = time.time() + int(d.get("expires_in", 7200)) - 120
            return self._token

    def setup_menu(self):
        menu = {"menu": {"items": [
            {"type": "send_message", "name": "聊聊天", "send_message": "陪我聊会儿"},
            {"type": "send_message", "name": "表情包", "send_message": "来个表情包"},
            {"type": "send_message", "name": "签到", "send_message": "/签到"},
            {"type": "send_message", "name": "上次聊啥", "send_message": "/上次"},
            {"type": "send_message", "name": "一键授权", "send_message": "/授权"},
            {"type": "send_message", "name": "功能", "send_message": "/帮助"},
        ]}}
        s, d = api(API_BASE + "/v2/menu", menu, method="PUT", token=self.token())
        log("MENU status=" + str(s))
        return s == 200

    def send_text(self, scope, target, text, msg_id=None, msg_type=0):
        base = API_BASE + ("/v2/users/" if scope == "c2c" else "/v2/groups/") + target + "/messages"
        body = {"content": str(text), "msg_type": msg_type}
        if msg_id:
            body["msg_id"] = msg_id
            k = msgid_safe(msg_id)
            self._seq[k] = self._seq.get(k, 0) + 1
            body["msg_seq"] = self._seq[k]
        s, d = api(base, body, method="POST", token=self.token())
        if s != 200:
            log("send_text status=" + str(s) + " body=" + json.dumps(d, ensure_ascii=False)[:180])
        return s == 200

    def typing(self, scope, target, msg_id):
        """像真人一样先显示「正在输入…」，失败不影响后续回复。"""
        if not msg_id:
            return
        base = API_BASE + ("/v2/users/" if scope == "c2c" else "/v2/groups/") + target + "/messages"
        body = {"msg_type": 6, "input_notify": {"command": 1}, "msg_id": msg_id}
        api(base, body, method="POST", token=self.token(), timeout=5)

    def send_sticker(self, scope, target, url, msg_id=None):
        if not url:
            return False
        up = API_BASE + ("/v2/users/" if scope == "c2c" else "/v2/groups/") + target + "/files"
        s, d = api(up, {"file_type": 1, "url": url, "srv_send_msg": False},
                   method="POST", token=self.token())
        fi = d.get("file_info") if isinstance(d, dict) else None
        if s != 200 or not fi:
            log("sticker upload status=" + str(s) + " body=" + json.dumps(d, ensure_ascii=False)[:180])
            return False
        base = API_BASE + ("/v2/users/" if scope == "c2c" else "/v2/groups/") + target + "/messages"
        body = {"content": " ", "msg_type": 7, "media": {"file_info": fi}}
        if msg_id:
            body["msg_id"] = msg_id
            k = msgid_safe(msg_id)
            self._seq[k] = self._seq.get(k, 0) + 1
            body["msg_seq"] = self._seq[k]
        s2, d2 = api(base, body, method="POST", token=self.token())
        if s2 != 200:
            log("sticker send status=" + str(s2) + " body=" + json.dumps(d2, ensure_ascii=False)[:180])
        return s2 == 200

    def reply(self, scope, target, text, msg_id, sticker_url=None):
        ok = self.send_text(scope, target, text, msg_id)
        if sticker_url:
            time.sleep(0.25)
            self.send_sticker(scope, target, sticker_url, msg_id)
        return ok

    def send_natural(self, scope, target, text, msg_id, key=None, split_chance=0.45):
        """真人节奏：模型一句话里有多个自然短句时按真人打字习惯拆成多条连发，
        每条间隔随句长随机；含链接的文本绝不拆条——拆了会丢绑定参数、链接失效。"""
        s = str(text or "").strip()
        if not s:
            return
        if "http://" in s or "https://" in s or len(s) > 160:
            self.send_text(scope, target, s, msg_id)
            return
        # Python 3.6 不允许零宽断言切分（ValueError: split() requires a non-empty pattern match）
        raw = re.split(r"([。！？!?…]+)", s)
        parts = []
        for i in range(0, len(raw), 2):
            seg = (raw[i] + (raw[i + 1] if i + 1 < len(raw) else "")).strip()
            if seg:
                parts.append(seg)
        # 两个以上自然短句就按真人节奏连发（有节制，不每次都拆）
        if len(parts) >= 2 and len(s) >= 10 and random.random() < split_chance:
            if len(parts) >= 3 and random.random() < 0.4:
                cuts = [parts[0], "".join(parts[1:-1]), parts[-1]]
            else:
                cuts = [parts[0], "".join(parts[1:])[:90]]
            delay = 0.4
            for i, seg in enumerate(cuts):
                if not seg:
                    continue
                if i > 0:
                    time.sleep(delay + random.uniform(0.15, 0.6) + min(len(seg) * 0.03, 0.8))
                self.send_text(scope, target, seg, msg_id)
                delay = 0.3
        else:
            self.send_text(scope, target, s, msg_id)

    def should_send_sticker(self, key, explicit=False, mood=False, chatting_image=False, chance=0.0):
        if mood:
            return False
        if explicit:
            return True
        hist = self.mem.history(key, 2)
        if any(x.get("r") == "bot" and x.get("img") for x in hist):
            return False
        if chatting_image:
            return random.random() < 0.30
        return random.random() < chance

    def send_with_mood(self, scope, target, text, msg_id, key,
                       explicit=False, mood=False, chatting_image=False, chance=0.0,
                       force_kw=None, hist=None):
        if self.should_send_sticker(key, explicit, mood, chatting_image, chance):
            u = STICKERS.pick_contextual(text, hist=hist, explicit=explicit)[0] if not force_kw else STICKERS.search(force_kw, force=explicit)
            if u:
                self.send_natural(scope, target, text, msg_id, key)
                time.sleep(0.25)
                self.send_sticker(scope, target, u, msg_id)
                self.mem.append(key, "bot", text, img=True)
                self._mark_chatter(key)
                return
        self.send_natural(scope, target, text, msg_id, key)
        self.mem.append(key, "bot", text)
        self._mark_chatter(key)
        # 表情包没上但情绪合适时，偶尔单补一条 QQ 官方小黄脸风格的 emoji，低频不刷屏
        if not mood and not explicit and len(text) <= 60 and random.random() < 0.12:
            face = random.choice(["😄", "😂", "😆", "🙂", "🤝"])
            time.sleep(random.uniform(0.4, 0.9))
            self.send_text(scope, target, face, msg_id)
            self.mem.append(key, "bot", face)

    def _mark_chatter(self, key):
        """群聊里说过话就记录时间戳，控制主动插话频率（7 分钟冷却）。"""
        if key.startswith("group:"):
            gid = key.split(":")[1]
            with LOCK:
                self.mem.db["group_chatter"][gid] = time.time()
                self.mem.dirty = True

    # ── 群规管教 ──
    def mute_member_official(self, gid, oid, until_ts, undo=False):
        """QQ 官方禁言接口，需群管理员身份；失败时机器人侧禁言仍生效。"""
        expire = "" if undo else dt.datetime.fromtimestamp(until_ts, TZ).isoformat(timespec="seconds")
        op = "del" if undo else "add"
        body = {"members": [{"op": op, "member_openid": oid, "mute_expire_at": expire}]}
        s, d = api(API_BASE + "/v2/groups/" + gid + "/restrict_chat_setting",
                   body, method="POST", token=self.token())
        if s != 200:
            log("OFFICIAL MUTE " + op + " status=" + str(s) + " body=" + json.dumps(d, ensure_ascii=False)[:160])
        return s == 200

    def check_abuse(self, text, scope, target, oid, name, role, msg_id):
        lvl = abuse_level(text)
        if not lvl or scope != "group" or role in ("owner", "admin"):
            return False
        strikes, muted, until = self.mem.mute(oid, target, lvl, text[:60])
        who = name or ("群友_" + oid[:6])
        if not muted:
            if strikes == 1:
                ans = who + "，说话客气点哈，这是第一次提醒，再犯我就记次数了 😊"
            else:
                ans = who + "，已经第 2 次了哦，再有一次就要禁言 " + str(int(MUTE_HOURS)) + " 小时啦，先冷静下～"
            self.reply(scope, target, ans, msg_id)
            log("MODERATE strike=" + str(strikes) + " oid=" + oid[:8])
        else:
            try:
                self.mute_member_official(target, oid, until)
            except Exception as e:
                log("OFFICIAL MUTE ERR " + type(e).__name__)
            ans = (who + "，群里骂人累计满 3 次，已按群规禁言 " + str(int(MUTE_HOURS)) +
                   " 小时（到 " + fmt_time(until) + "）。期间签到、私聊和功能都暂停，到期自动恢复。")
            self.reply(scope, target, ans, msg_id)
            log("MODERATE MUTED until=" + fmt_time(until) + " oid=" + oid[:8])
        return True

    def muted_answer(self, oid, text):
        p = self.mem.profile(oid)
        until = float(p.get("muted_until") or 0)
        if not until or until <= time.time():
            return None
        if not MUTE_QUERY_RE.search(text or ""):
            return None
        left = max(1, int((until - time.time()) / 60))
        return ("因为多次在群里骂人，已按群规禁言到 " + fmt_time(until) +
                "，还剩约 " + str(left) + " 分钟。期间签到、私聊和功能都不开放，到点自动恢复～")

    # ── 一键授权与私人记录 ──
    def start_auth(self, oid, scope, target, msg_id):
        s, d = api(QQ_BIND_ORIGIN + "/api/qq-bind/issue", {"openid": oid},
                   method="POST", headers=bind_headers("issue"), timeout=10)
        url = str(d.get("url") or "")
        if s != 200 or not url.startswith("https://"):
            return "这会儿官网授权没连上，稍等下再发「/授权」试试 😅"
        token = url.split("t=", 1)[-1].split("&", 1)[0]
        with LOCK:
            self.mem.db["pending_auth"][token] = {"oid": oid, "t": int(time.time())}
            self.mem.dirty = True
            self.mem.flush()
        return ("点一下，直接进官网登录并一键绑定 👉 " + url +
                "\n（不用复制码，10 分钟内有效；只核验身份、关联私人记录，不开放服务器控制）")

    def verify_email_login(self, email, password, p):
        """只做一次性官网核验，不保存密码或 token，不开放服务器控制。"""
        try:
            req = urllib.request.Request(
                EDGE_LOGIN_URL,
                data=json.dumps({"account": email, "password": password}, ensure_ascii=False).encode("utf-8"),
                headers={"Content-Type": "application/json"}, method="POST")
            with urllib.request.urlopen(req, timeout=8) as r:
                d = json.loads(r.read().decode("utf-8"))
            if d.get("ok"):
                p["account"] = d.get("user", {}).get("login") or email
                p["name"] = d.get("user", {}).get("name") or p.get("name") or email.split("@")[0]
                p["verified_at"] = today()
                self.mem.dirty = True
                self.mem.flush()
                return ("身份核验通过：" + str(p["account"]) + " 🔒\n"
                        "已解锁私人记录，输入「我的记录」看看；不保存登录凭证，也不开放服务器控制。")
        except urllib.error.HTTPError as e:
            if e.code == 401:
                return "邮箱或密码不对，也可以私聊发「授权」直接进官网一键登录～ 🔒"
        except Exception as e:
            log("login err=" + type(e).__name__)
        return "这会儿核验服务没连上，稍等下再试 😅"

    def do_login(self, body_text, p, oid, scope, target, msg_id):
        parts = body_text.strip().split()
        if len(parts) >= 3 and "@" in parts[1]:
            return self.verify_email_login(parts[1].strip().lower(), parts[2].strip(), p)
        # 真人式分步：先要邮箱，再要密码（只留在内存，不落盘、不记日志）
        with LOCK:
            if not hasattr(self, "login_steps"):
                self.login_steps = {}
            self.login_steps[oid] = {"step": "email", "t": time.time()}
        return "好呀，先发你的官网邮箱～（不想打字也可以直接发「授权」进官网一键登录）🔒"

    def login_step(self, oid, text, p):
        """分步登录状态机；返回 None 表示当前不在登录流程或已结束。"""
        steps = getattr(self, "login_steps", {})
        st = steps.get(oid)
        if not st:
            return None
        if time.time() - float(st.get("t") or 0) > 300:
            steps.pop(oid, None)
            return None
        t = (text or "").strip()
        if t in ("/取消", "取消", "算了", "不登录了"):
            steps.pop(oid, None)
            return "好嘞，先不绑啦～"
        if st.get("step") == "email":
            if not re.match(r"^[^\s@]+@[^\s@]+\.[^\s@]+$", t):
                return None
            st["email"] = t.lower()
            st["step"] = "password"
            st["t"] = time.time()
            return "收到，再发密码就行（只做一次性核验，不保存、不记录）🔒"
        if st.get("step") == "password":
            email = st.get("email", "")
            steps.pop(oid, None)
            return self.verify_email_login(email, t, p)
        return None

    def private_records(self, oid, p):
        acc = p.get("account")
        head = "已核验：" + str(acc) if acc else "还没核验身份，发「/授权」点一下就能绑"
        pts = int(p.get("points", 0))
        notes = list(p.get("notes") or [])[-3:]
        recs = self.mem.all_user_sessions(oid, acc, limit=5)
        lines = ["**你的私人记录**", head, "签到积分 " + str(pts)]
        if notes:
            lines.append("备忘：" + "；".join(str(x)[:36] for x in notes))
        if recs:
            lines.append("最近聊过：" + " / ".join("[" + k + "]" + t for k, t in recs))
        if p.get("mood"):
            lines.append("情绪记录(" + str(p["mood"].get("day")) + ")：" + str(p["mood"].get("text"))[:40])
        return "\n".join(lines)

    def auth_poll_loop(self):
        while True:
            try:
                with LOCK:
                    pending = dict(self.mem.db.get("pending_auth") or {})
                done_oids = set()
                for token, info in pending.items():
                    oid = str(info.get("oid") or "")
                    if time.time() - int(info.get("t") or 0) > 660 or not oid:
                        with LOCK:
                            self.mem.db["pending_auth"].pop(token, None)
                            self.mem.dirty = True
                        continue
                    if oid in done_oids:
                        continue
                    s, d = api(QQ_BIND_ORIGIN + "/api/qq-bind/status", {"openid": oid},
                               method="POST", headers=bind_headers("status"), timeout=8)
                    if s == 200 and d.get("bound"):
                        u = d.get("user") or {}
                        p = self.mem.profile(oid)
                        p["account"] = u.get("login") or u.get("name") or "官网已授权"
                        p["name"] = u.get("name") or p.get("name") or ""
                        p["verified_at"] = today()
                        p["qq_bound_at"] = d.get("boundAt")
                        self.mem.dirty = True
                        self.send_text("c2c", oid,
                                       "授权成功，已绑定官网账号 " + str(p["account"]) + " 🔒\n"
                                       "你的私人记录解锁啦，发「我的记录」就能看～")
                        log("AUTH CONFIRMED oid=" + oid[:8] + " account=" + str(p["account"]))
                        done_oids.add(oid)
                        with LOCK:
                            for k, v in list(self.mem.db["pending_auth"].items()):
                                if str(v.get("oid") or "") == oid:
                                    self.mem.db["pending_auth"].pop(k, None)
                            self.mem.dirty = True
                self.mem.flush()
            except Exception as e:
                log("AUTH POLL ERR " + type(e).__name__)
            time.sleep(8)

    # ── 指令 ──
    def handle_command(self, cmd, scope, target, oid, msg_id, body, name="", role=""):
        c = cmd.lower()
        p = self.mem.profile(oid)
        key = (("c2c:" if scope == "c2c" else "group:" + target + ":") + oid)
        if c in ("/授权", "授权", "/一键授权", "一键授权", "/绑定", "绑定"):
            if scope != "c2c":
                return "一键授权请私聊我发，链接只发给你本人 🔒", None
            return self.start_auth(oid, scope, target, msg_id), None
        if c == "/登录" or c.startswith("/登录 ") or c.startswith("登录 "):
            if scope != "c2c":
                return "账号登录请私聊我发，别在群里发密码哈 🔒", None
            return self.do_login(body, p, oid, scope, target, msg_id), None
        if c in ("/签到", "签到"):
            if scope != "group":
                return "进群 @我 发「签到」就能打卡哦 😄", None
            ok, streak, pts = self.mem.checkin(oid, target, name)
            if not ok:
                return "今天已经签过到啦，别贪心～ 连续 " + str(streak) + " 天，积分 " + str(pts) + " ✨", None
            # QQ 回复会自动带 @，正文里再拼名字会变成「@xxx xxx 签到成功」重复两次
            return ("签到成功！连续 " + str(streak) +
                    " 天，积分 " + str(pts) +
                    ("，继续保持呀 🔥" if streak >= 3 else "，今天也顺顺利利 😄")), None
        if c in ("/签到榜", "签到榜"):
            if scope != "group":
                return "这个榜单是群里的，进群 @我 看哦 😄", None
            rows = self.mem.board(target)
            if not rows:
                return "今天还没人签到，来抢个第一 😄", None
            lines = ["**今日签到榜**"]
            for i, row in enumerate(rows, 1):
                lines.append(str(i) + ". " + row[0] + " · 连续 " + str(row[1]) + " 天 · " + str(row[2]) + " 分")
            return "\n".join(lines), None
        if c in ("/上次", "上次聊啥", "我们上次聊了什么", "/上次聊啥"):
            hist = [x["c"] for x in self.mem.history(key, 10) if x.get("r") == "user"]
            cross = self.mem.cross_context(oid, key, p.get("account"))
            if not hist and not cross:
                return "咱俩才刚认识呢，还没聊过啥 😄 想从哪句开始？", None
            parts = []
            if hist:
                parts.append("上次在这儿聊的是：「" + str(hist[-1])[:50] + "」")
            parts.extend(cross)
            return "\n".join(parts), None
        if c in ("/我的记录", "我的记录", "私人记录"):
            return self.private_records(oid, p), None
        if c in ("/帮助", "帮助", "功能", "能干嘛", "菜单", "/功能"):
            return ("能陪你唠嗑、接梗、斗图、写代码、记着上次聊过啥；群里直接说「签到」「签到榜」「帮助」就行，"
                    "不用打斜杠，新人进群我会欢迎，骂人我也会按群规管。\n"
                    "私聊发「/授权」一键绑定解锁私人记录；发「/赞助」看赞助入口。"), None
        if c in ("/我", "我的账号", "绑定状态"):
            email = p.get("account", "")
            return ("已核验：" + email + "（只解锁私人记录，无服务器权限）" if email
                    else "还没核验过身份，私聊发「/授权」点一下就行 😄"), None
        if c in ("/退出", "退出登录"):
            if p.get("account"):
                for k in ("account", "verified_at", "token", "uid"):
                    p.pop(k, None)
                self.mem.dirty = True
                self.mem.flush()
                return "已退出绑定～", None
            return "本来就没登录呀 😄", None
        if c in ("/记一下", "记一下", "/备忘", "备忘"):
            rest = body.strip().split(None, 1)
            note = rest[1].strip() if len(rest) > 1 else ""
            if not note:
                notes = p.get("notes") or []
                if not notes:
                    return "还没记过事儿呢，发「记一下 内容」我就替你记着 😄", None
                return "替你记着：" + "；".join(str(x)[:40] for x in notes[-3:]), None
            notes = p.setdefault("notes", [])
            notes.append(note[:120])
            del notes[:-10]
            self.mem.dirty = True
            self.mem.flush()
            return "记下啦：「" + note[:60] + "」", None
        if c in ("/赞助", "赞助", "支持一下"):
            try:
                s, d = api(EDGE_BASE + "/api/afdian-probe", timeout=5)
                txt = ""
                if s == 200 and isinstance(d, dict):
                    maker = d.get("maker") or d.get("name") or ""
                    if maker:
                        txt = "（爱发电：" + str(maker)[:30] + "）"
            except Exception:
                txt = ""
            return "赞助入口：" + SPONSOR_URL + " " + txt + " ☕", None
        if c in ("/骰子", "掷骰子", "摇骰子", "骰子"):
            return "🎲 掷出了 " + str(random.randint(1, 6)) + " 点！", STICKERS.search("开心") if random.random() < 0.3 else None
        if c in ("/猜拳", "石头剪刀布", "猜拳"):
            return "我出「" + random.choice(["石头", "剪刀", "布"]) + "」，你出啥～ ✊✌️🖐️", None
        if c in ("/抽签", "今日运势", "抽签", "运势"):
            signs = ["上上签：今天干啥都顺，冲！", "上签：有惊喜，留意身边的小事 ✨",
                     "中签：稳稳当当，别急着冒险", "小吉：适合摸鱼和喝奶茶 🐟",
                     "平签：平平淡淡才是真，早点休息～"]
            return random.choice(signs), STICKERS.search("加油") if random.random() < 0.25 else None
        if c in ("/群规", "群规"):
            return ("群规：好好说话不骂人。提醒 1 次、警告 2 次，满 3 次禁言 " +
                    str(int(MUTE_HOURS)) + " 小时，期间签到和私聊都暂停，到点自动恢复～"), None
        if c in ("/违规记录", "违规记录"):
            if role not in ("owner", "admin"):
                return "这个只有群主/管理员能看哦 😄", None
            rows = [(oid, p.get("name") or oid[:6], int(p.get("strikes", 0)), len(p.get("violations") or []))
                    for oid, p in self.mem.db["profiles"].items() if p.get("violations")]
            if not rows:
                return "本群目前没有违规记录～", None
            return "违规记录：" + "；".join(str(r[1]) + " 当前" + str(r[2]) + "次/累计" + str(r[3]) + "次" for r in rows[:5]), None
        if c in ("/解禁", "解禁"):
            if role not in ("owner", "admin"):
                return "这个只有群主/管理员能操作哦 😄", None
            muted = [(oid, p.get("name") or oid[:6]) for oid, p in self.mem.db["profiles"].items()
                     if float(p.get("muted_until") or 0) > time.time()]
            if not muted:
                return "当前没有正在禁言的成员～", None
            oid, nm = muted[0]
            self.mem.profile(oid)["muted_until"] = 0
            self.mem.dirty = True
            self.mem.flush()
            try:
                self.mute_member_official(target, oid, 0, undo=True)
            except Exception as e:
                log("OFFICIAL UNMUTE ERR " + type(e).__name__)
            return "已给 " + nm + " 解除禁言～", None
        return None, None

    # ── 事件处理 ──
    def handle_event(self, ev_type, d):
        if ev_type == "GROUP_MEMBER_ADD":
            gid = str(d.get("group_openid") or "")
            if gid:
                u = STICKERS.search("你好") if random.random() < 0.6 else None
                self.reply("group", gid, "欢迎新朋友进群～我是群里的聊天搭子，签到、斗图、唠嗑、管群规都找我 😄", None, u)
                log("WELCOME NEW MEMBER group=" + gid[:8])
            return
        if ev_type == "FRIEND_ADD":
            oid = str(d.get("openid") or "")
            if oid:
                self.send_text("c2c", oid, "加好啦～以后随时找我聊天，私聊发「/授权」可一键绑定你的私人记录 😄")
                log("FRIEND ADD oid=" + oid[:8])
            return
        if ev_type in ("C2C_MSG_REJECT", "C2C_MSG_RECEIVE"):
            log("PROACTIVE PERM " + ev_type)
            return
        if ev_type not in ("C2C_MESSAGE_CREATE", "GROUP_AT_MESSAGE_CREATE", "GROUP_MESSAGE_CREATE"):
            return

        msg_id = str(d.get("id") or "")
        author = d.get("author") or {}
        if author.get("bot"):
            return
        is_group = ev_type.startswith("GROUP")
        is_at = ev_type == "GROUP_AT_MESSAGE_CREATE"
        if is_group:
            scope = "group"
            target = str(d.get("group_openid") or "")
            oid = str(author.get("member_openid") or author.get("user_openid") or "")
            role = str(author.get("member_role") or "")
            name = str(author.get("member_nickname") or author.get("username") or "")
        else:
            scope = "c2c"
            target = str(d.get("user_openid") or author.get("user_openid") or "")
            oid = target
            role = ""
            name = str(author.get("username") or "")
        if not target or not oid:
            return

        raw_content = str(d.get("content") or "").strip()
        attachments = d.get("attachments") or []
        # 官方语音附件带 ASR 文本，能真正听懂语音
        asr = ""
        for a in attachments:
            if isinstance(a, dict) and a.get("asr_refer_text"):
                asr = str(a.get("asr_refer_text")).strip()
                break
        has_image = any(str(a.get("content_type") or "").startswith("image/") or
                        re.search(r"\.(png|jpe?g|gif|webp|bmp)$", str(a.get("filename") or ""), re.I)
                        for a in attachments if isinstance(a, dict))
        image_url = ""
        for a in attachments:
            if isinstance(a, dict) and str(a.get("content_type") or "").startswith("image/"):
                image_url = str(a.get("url") or "")
                break
        nudge = bool(d.get("nudge")) or int(d.get("message_type") or 0) == 104

        faces = re.findall(r"\[表情[:：]?([^\]]+)\]|/([一-龥A-Za-z0-9]{1,6})", raw_content)
        face_words = [FACE_WORDS.get((a or b).strip(), "") for a, b in faces]
        face_words = [w for w in face_words if w]
        text = re.sub(r"\[表情[:：]?[^\]]+\]", "", raw_content).strip()
        # 群里 @机器人 签到 / @机器人 /签到：把官方 <@openid> 占位剥掉再走命令匹配
        text = re.sub(r"<@!?[0-9A-Za-z_-]{6,}>", "", text).strip()
        # 群里喊它名字不算内容：「机器人你在干嘛」→「你在干嘛」
        text = re.sub(r"^(?:机器人|小助手|搭子|小[mM]|mox)[，,、:：\s]*", "", text, flags=re.I).strip() or text
        if not text and asr:
            text = asr
        if nudge and not text:
            text = "戳一戳"
        # 引用消息：他能看懂「引用了谁说的话」再回应
        quote = extract_quote(d)
        quoted_text = ("（他引用了一条消息说：「" + quote[:50] + "」）" if quote else "") + text

        p = self.mem.profile(oid)
        if name:
            p["name"] = name[:24]
            self.mem.dirty = True

        key = (("c2c:" if scope == "c2c" else "group:" + target + ":") + oid)
        safe_log = "/登录 ***" if (text.startswith("/登录") or text.startswith("登录 ")) else text[:40]
        login_state = getattr(self, "login_steps", {}).get(oid) or {}
        if login_state.get("step") == "password" and text:
            safe_log = "***"
        log("IN " + ev_type + " oid=" + oid[:8] + " text=" + safe_log +
            (" +IMG" if has_image else "") + (" +FACE" if face_words else "") +
            (" +ASR" if asr else "") + (" +NUDGE" if nudge else ""))

        # 禁言期间：只回答「怎么了/什么时候结束」，其他一律静默
        if self.mem.is_muted(oid):
            ans = self.muted_answer(oid, text)
            if ans:
                self.reply(scope, target, ans, msg_id)
            return

        # 群规管教（优先级高于普通对话）
        if self.check_abuse(text, scope, target, oid, name, role, msg_id):
            return

        explicit = bool(STICKER_REQUEST_RE.search(text))
        mood = bool(EMOTION_RE.search(text)) and not explicit
        is_login_cmd = text.startswith("/登录") or text.startswith("登录 ")

        # 服务器控制边界：无论是否登录一律拒绝
        if not is_login_cmd and SERVER_CONTROL_RE.search(text):
            self.reply(scope, target, "这个我不插手哈～我只陪你聊天、群里签到斗图这些 😄", msg_id)
            self.mem.append(key, "user", text)
            self.mem.append(key, "bot", "这个我不插手哈～")
            return

        # 分步真人登录：先要邮箱、再要密码，一次性核验，不落盘不记日志
        if scope == "c2c" and not text.startswith("/"):
            login_ans = self.login_step(oid, text, p)
            if login_ans:
                self.reply(scope, target, login_ans, msg_id)
                self.mem.append(key, "bot", "（身份核验流程）")
                return

        # 命令（含不带斜杠的常用语、@机器人前缀、自然说法）
        # 群里 @机器人 说「签到」/「帮我签个到」/「打卡了」都能听懂，不强制 /
        nat = re.sub(r"<@!?\w+>", "", text).strip()
        nat = re.sub(r"^@[\u4e00-\u9fa5\w-]{1,16}\s*", "", nat).strip()
        nat_alias = re.match(
            r"^(?:帮我|给我|帮忙|麻烦你|麻烦)?(?:签到|签个到|打个卡|打卡(?:了|一下)?|报到)[!！~～。\s]*$", nat)
        nat_alias2 = re.match(
            r"^(?:看看|查一下|查询)?(?:签到榜|签到排行(?:榜)?|排行榜|谁签到(?:最多|了)?)[!！~～。\s?？]*$", nat)
        first = nat.split()[0] if nat.split() else ""
        if nat_alias:
            ans, st = self.handle_command("签到", scope, target, oid, msg_id, nat, name, role)
            if ans:
                self.reply(scope, target, ans, msg_id, st)
                self.mem.append(key, "user", text)
                self.mem.append(key, "bot", ans)
                return
        if nat_alias2:
            ans, st = self.handle_command("签到榜", scope, target, oid, msg_id, nat, name, role)
            if ans:
                self.reply(scope, target, ans, msg_id, st)
                self.mem.append(key, "user", text)
                self.mem.append(key, "bot", ans)
                return
        if text.startswith("/") or first in (
                "签到", "签到榜", "帮助", "功能", "菜单", "上次", "上次聊啥",
                "我的记录", "私人记录", "授权", "一键授权", "赞助", "骰子",
                "猜拳", "抽签", "群规", "记一下", "备忘", "怎么了"):
            ans, st = self.handle_command(first, scope, target, oid, msg_id, text, name, role)
            if ans:
                if st:
                    self.reply(scope, target, ans, msg_id, st)
                else:
                    self.send_with_mood(scope, target, ans, msg_id, key,
                                        explicit=explicit, mood=mood, chance=0.0)
                return

        # 认人：用 QQ 官方下发的群昵称回答，不靠模型猜
        if re.search(r"^(我是谁|我是谁呀|我叫什么|我叫什么|认得我吗|认识我吗)[!！?？~～。\s]*$", text):
            who = name or p.get("name") or ("群友_" + oid[:6])
            ans = "你是「" + who + "」呀～我记着呢 😄"
            self.reply(scope, target, ans, msg_id)
            self.mem.append(key, "user", text)
            self.mem.append(key, "bot", ans)
            return

        # 全量群消息：每条都进群公共上下文（带说话人），插话决策共用
        if is_group:
            speaker = name or ("群友_" + oid[:6])
            self.mem.append("group:" + target + ":all", "user", speaker + "：" + quoted_text[:120])
        speak = True
        if ev_type == "GROUP_MESSAGE_CREATE" and not is_at:
            # 不一定要 @：叫它名字、引用它的话、顺着它刚才的话接着说，都算在跟它说话
            prev = self.mem.history("group:" + target + ":all", 6)
            last_bot = ""
            for x in reversed(prev):
                if x.get("r") == "bot":
                    last_bot = str(x.get("c") or "")
                    break
            quoted_to_me = bool(quote and last_bot and
                                (quote[:8] in last_bot or last_bot[:8] in quote))
            called = bool(
                "<@" in raw_content
                or re.search(r"机器人|小助手|搭子|小[mM]|mox|bot", raw_content, re.I)
                or re.search(r"^(@?[\u4e00-\u9fa5\w-]{1,8})?\s*(喂|哎|诶)[，,、\s]*你", text)
                or re.search(r"^(你说|你觉得|你看|你帮|你以为|你说呢|你怎么看|你行吗|你会吗)", text)
                or ("@" in raw_content and ("机器人" in text or "搭子" in text))
            )
            with LOCK:
                last_chatter = float(self.mem.db["group_chatter"].get(target) or 0)
            gap = time.time() - last_chatter
            hot = bool(explicit or mood or nudge or CODE_RE.search(text) or
                       QUESTION_RE.search(text) or SOCIAL_RE.search(text) or should_search(text) or
                       re.search(r"笑死|卧槽|我靠|绝了|离谱|厉害|真的假的|牛|新[歌片游]|上架|发布", text))
            # 刚跟它聊完（例：它回一句、你接着补下一句）→ 几乎都接住，别装死
            following_up = gap < 150 and (bool(QUESTION_RE.search(text)) or bool(mood) or len(text) <= 30)
            if called or quoted_to_me:
                speak = True
            elif following_up:
                speak = random.random() < 0.93
            elif hot:
                speak = gap > 60 and random.random() < 0.55
            else:
                speak = gap > 420 and random.random() < 0.06
            if not speak:
                return

        self.mem.append(key, "user", quoted_text or ("[表情包]" if has_image else "[表情]"))

        if nudge:
            u = STICKERS.search("调皮", force=True)
            self.reply(scope, target, "戳我干嘛～找我有事直接说 😄", msg_id, u)
            self.mem.append(key, "bot", "戳我干嘛～", img=bool(u))
            return

        if explicit:
            STICKERS.learn(text)
        if has_image or face_words or explicit:
            # 真能看图时（配置了视觉模型）给真实描述，不瞎猜人脸
            real_vision = vision_reply(image_url) if image_url else None
            if face_words and not text:
                lead = face_words[0] + "～收到 😄"
            elif explicit and not text and not real_vision:
                u, _ = STICKERS.pick_contextual("斗图", explicit=True)
                self.reply(scope, target, "接住！", msg_id, u)
                self.mem.append(key, "bot", "接住！", img=bool(u))
                return
            elif real_vision:
                lead = real_vision
            elif not text:
                now = dt.datetime.now(TZ)
                if (now.month, now.day) == (1, 1):
                    lead = random.choice(["元旦限定款是吧～新年快乐呀 🥳", "元旦表情包，新年快乐 🎉"])
                else:
                    lead = random.choice([
                        "这张图有梗 😂", "收到啦～", "好家伙，被这张图逗到了 😂",
                        "这个我收下了 😄", "懂了，这情绪我 get 到了～",
                    ])
            else:
                lead = ""
            if lead:
                u = STICKERS.pick_contextual(text or "斗图", explicit=explicit)[0] if (explicit or has_image) else None
                self.reply(scope, target, lead, msg_id, u)
                self.mem.append(key, "bot", lead, img=bool(u))
                return
            if text and not has_image and not mood and explicit:
                u = STICKERS.pick_contextual(text, explicit=True)[0]
                if u:
                    self.reply(scope, target, random.choice(["给你挑了一张～", "接住 😄"]), msg_id, u)
                    self.mem.append(key, "bot", "给你挑了一张～", img=True)
                    return

        ctx = context_system(name, key, p, self.mem)

        # 现实事实快答（天气/时间/日期/节日）：代码直答，不让 0.5B 瞎猜
        fact = self.fact_reply(text, oid, p)
        if fact:
            self.send_with_mood(scope, target, fact, msg_id, key, chance=0.0)
            if is_group:
                self.mem.append("group:" + target + ":all", "bot", fact)
            return

        # 求夸/社交梗（帅不帅/好看吗）：按朋友口吻接，不交给 0.5B 瞎评长相
        if SOCIAL_RE.search(text) and len(text) <= 30:
            subj = ""
            mm = re.search(r"(?:^|[@\s，,。：:])([\u4e00-\u9fa5A-Za-z0-9_]{2,6})"
                           r"(?:帅|好看|美|可爱|酷|牛|厉害|强|像不像|像)", text)
            if mm:
                subj = mm.group(1).rstrip("帅不美可爱吗呢呀啊挺好的")
            if re.search(r"我(帅|好看|美|可爱|酷|牛|厉害|强)|我帅不|我像", text):
                ans = random.choice(["那还用问，必须的 😏", "帅啊，这问题问得有点多余哈 😂",
                                     "你自己心里没数吗，妥妥的 ✨", "必须的，今天尤其帅 😄"])
            elif subj and subj not in ("你", "他", "她", "它", "这个人", "那个人"):
                ans = subj + "啊？" + random.choice(["帅的，你朋友能差哪儿去 😄", "还行吧哈哈，反正没我帅 😏",
                                                    "挺精神一个人，夸就完事了 😄", "我听着都替他高兴 😂"])
            elif "你" in text:
                ans = random.choice(["我啊？凑合看吧，主要靠嘴皮子吃饭 😂", "我？一个嘴碎的搭子而已，别夸我 😄"])
            else:
                ans = random.choice(["帅啊，这还用想 😏", "那必须的，别谦虚 😄", "挺行的，我站他 😏"])
            self.send_with_mood(scope, target, ans, msg_id, key, chance=0.0)
            if is_group:
                self.mem.append("group:" + target + ":all", "bot", ans)
            return

        if mood:
            self.mem.remember_mood(oid, text)
            empathy = [
                "这么晚还摊上这事儿…到底是哪头先顶不住的？",
                "听着就憋屈，具体是咋回事，愿意说就慢慢讲～",
                "撑到现在已经够耗人了，先别硬扛，跟我说说卡在哪儿？",
                "这滋味我光听着都替你闷，是今天才发生的还是憋好几天了？",
            ]
            hist_key = ("group:" + target + ":all") if is_group else key
            hist = self.mem.history(hist_key, 6)
            messages = [{"role": "assistant" if x["r"] == "bot" else "user", "content": x["c"]}
                        for x in hist]
            self.typing(scope, target, msg_id)
            if random.random() < 0.35:
                self.send_text(scope, target, "嗯…我在看", msg_id)
                time.sleep(0.35)
            ans = model_reply(messages, system=EMPATHY_SYSTEM,
                              fallback=random.choice(empathy), max_chars=90, deep=True, ctx=ctx)
            self.send_with_mood(scope, target, ans, msg_id, key, mood=True, hist=hist)
            return

        if CODE_RE.search(text):
            self.typing(scope, target, msg_id)
            hist_key = ("group:" + target + ":all") if is_group else key
            hist = self.mem.history(hist_key, 6)
            messages = [{"role": "assistant" if x["r"] == "bot" else "user", "content": x["c"]}
                        for x in hist]
            if random.random() < 0.45:
                self.send_text(scope, target, "稍等，我捋一下～", msg_id)
                time.sleep(0.35)
            ans = model_reply(
                messages, system=CODE_SYSTEM,
                fallback="这段我得捋一下，你把具体报错或想要的效果发我，我给你写能跑的版本～",
                max_chars=260, deep=True, ctx=ctx)
            self.send_with_mood(scope, target, ans, msg_id, key, mood=True, hist=hist)
            return

        # 日常对话一律走真·本地模型（快聊常驻；复杂/理解类走深聊策略）
        # 内置秒回只在本地模型完全不可用做应急，绝不冒充模型
        self.typing(scope, target, msg_id)
        # 群聊读全量上下文（含其他人的发言），才能接住群里你一句我一句的话题
        if is_group:
            hist = self.mem.history("group:" + target + ":all", 10)
        else:
            hist = self.mem.history(key, 8)
        messages = [{"role": "assistant" if x["r"] == "bot" else "user", "content": x["c"]} for x in hist]
        cross = self.mem.cross_context(oid, key, p.get("account"))
        if cross:
            ctx = ctx + " 同一用户在别处聊过：" + "；".join(cross) + "（自然记住，别主动提来源）"
        if has_image:
            messages.append({"role": "system", "content": "对方刚发了一张表情包，不要描述图中长相或人物，自然接话即可。"})
        is_deep = bool(len(text) > 60 or re.search(r"分析|为什么|怎么理解|仔细|深入|解释一下|怎么说|怎么看", text))
        if not is_deep:
            fast0 = self.quick_reply(text, only_rules=True)
            if fast0:
                self.send_with_mood(scope, target, fast0[0], msg_id, key, chance=0.0, hist=hist)
                return
        if is_deep and random.random() < 0.35:
            self.send_text(scope, target, "我想想哈～", msg_id)
            time.sleep(0.35)
        # 联网搜索：显式指令或时效/知识类问题才搜（机器人自己决定），资料喂给模型
        search_extra = ""
        if should_search(text):
            with LOCK:
                if not hasattr(self, "_last_search"):
                    self._last_search = {}
                last_s = float(self._last_search.get(key) or 0)
                self._last_search[key] = time.time()
            if time.time() - last_s > 15:
                found = lookup_web(text)
                if found:
                    search_extra = found[:180]
                    messages.append({"role": "system",
                                     "content": "你刚上网查到的资料（回答以此为准，别编造）：" + search_extra})
        ans = wiki_direct_answer(search_extra) if search_extra else ""
        if not ans:
            ans = model_reply(messages, fallback="", max_chars=110, deep=is_deep, ctx=ctx)
        if not ans:
            if search_extra:
                ans = "查了下，" + search_extra[:80]
            else:
                # 模型挂掉的应急：疑问句老实承认答不上（绝不答非所问），寒暄走规则表
                log("LOCAL MODEL DOWN -> honest fallback")
                ans = self.honest_fallback(text)
        self.send_with_mood(scope, target, ans, msg_id, key,
                            chatting_image=has_image, chance=0.0, hist=hist)
        if is_group:
            self.mem.append("group:" + target + ":all", "bot", ans)

    def honest_fallback(self, text):
        """模型不可用时的应急话术。原则：宁可承认答不上，也绝不拿「接着说～」答非所问。"""
        fast = self.quick_reply(text, only_rules=True)
        if fast:
            return fast[0]
        # 求夸/求捧场的社交互动：像朋友一样接梗，绝不「说不准」
        if SOCIAL_RE.search(text or ""):
            return random.choice([
                "那还用问，必须的 😏",
                "帅啊，还用问？你心里不早有数了 😂",
                "可以可以，这波稳的 ✨",
                "别谦虚了，就是你了 😄",
            ])
        if QUESTION_RE.search(text or ""):
            return random.choice([
                "这个我还真答不上来 😅 你查到啥了跟我说说",
                "我说不准，别被我带偏哈",
                "这题超纲了，等我脑子转起来再答你 😵",
                "不太确定诶，你怎么看？",
            ])
        return random.choice([
            "嗯，这句我接不上嘴，你接着说",
            "在听，你继续～",
            "行，先记下了",
        ])

    def fact_reply(self, text, oid, p):
        """现实现实事实快答：天气/时间/日期/星期/节日。代码级保证正确，不让 0.5B 瞎编。"""
        t = (text or "").strip()
        if not t or len(t) > 40:
            return None
        now = dt.datetime.now(TZ)

        # —— 天气 ——
        weather_kw = re.search(r"天气|气温|温度|下雨|下雪|冷不冷|热不热|多少度|几度", t)
        if weather_kw and (re.search(r"[?？]|吗|呢|怎么样|咋样|如何|多少度|几度|冷不冷|热不热|下雨|下雪", t)
                           or t in ("天气", "今天天气", "明天天气")):
            if re.search(r"天气(真|太|挺|很)(好|不错|棒|舒服)", t):
                return None  # 「天气真好」是感叹，不抢话
            city = None
            m = re.search(r"([\u4e00-\u9fa5]{2,5})(?:今天|明天|后天)?(?:的)?(?:天气|气温|温度|冷不冷|热不热|下雨|下雪)", t)
            if m:
                c = m.group(1)
                if c not in ("今天", "明天", "后天", "昨天", "现在", "这边", "那边", "我们", "你们",
                             "他们", "这个", "那个", "什么", "群里", "帮我", "看看", "查一下", "这边"):
                    city = c
            if not city:
                city = p.get("city")
            if not city:
                p["ask_city_ts"] = time.time()
                self.mem.dirty = True
                return "你在哪个城市呀？说一声我记下来，以后问天气我直接报"
            return self.weather_answer(city)

        # —— 等用户报城市（上一轮问了「哪个城市」）——
        ask_ts = float(p.get("ask_city_ts") or 0)
        if ask_ts and time.time() - ask_ts < 600:
            m = re.match(r"^(?:我在|在)?([\u4e00-\u9fa5]{2,6})[呀啊呢吧!！。.\s]*$", t)
            if m and m.group(1) not in ("不知道", "你呢", "你说呢", "随便", "忘了"):
                city = m.group(1)
                p["city"] = city
                p["ask_city_ts"] = 0
                self.mem.dirty = True
                return self.weather_answer(city)

        # —— 节日 ——
        if re.search(r"(什么|啥|哪个)\s*(节|节日|日子)", t):
            offset = 0
            label = "今天"
            if "昨天" in t:
                offset, label = -1, "昨天"
            elif "前天" in t:
                offset, label = -2, "前天"
            elif "明天" in t:
                offset, label = 1, "明天"
            elif "后天" in t:
                offset, label = 2, "后天"
            d = (now + dt.timedelta(days=offset)).date()
            nm = festival_of(d)
            if nm:
                return label + "（" + str(d.month) + "月" + str(d.day) + "日）是" + nm + "呀"
            return label + "（" + str(d.month) + "月" + str(d.day) + "日）不是啥节日，普通一天"

        # —— 时间 / 日期 / 星期 ——
        if re.search(r"现在(是)?(什么|几)(时候|时间)了?|什么时候了[?？]*$|几点了|几号了|今天(是)?(几月几(号|日)|几号|星期几|周几|礼拜几)", t) \
                or t in ("今天几号", "今天星期几", "今天周几", "几点了", "现在几点"):
            return "现在是 " + str(now.month) + "月" + str(now.day) + "日 星期" + \
                   "一二三四五六日"[now.weekday()] + " " + now.strftime("%H:%M")

        m = re.search(r"(昨天|明天|前天|后天)(是)?(星期几|周几|礼拜几|几号|几月几[号日]|什么日子)", t)
        if m:
            off = {"前天": -2, "昨天": -1, "明天": 1, "后天": 2}[m.group(1)]
            dd = (now + dt.timedelta(days=off)).date()
            if "号" in m.group(3) or "月" in m.group(3) or "日子" in m.group(3):
                return m.group(1) + "是" + str(dd.month) + "月" + str(dd.day) + "日"
            return m.group(1) + "是星期" + "一二三四五六日"[dd.weekday()]

        # 节日反查：春节什么时候
        m = re.search(r"([\u4e00-\u9fa5]{1,4}(?:节|除夕|元旦|圣诞|情人节|万圣夜|跨年))(?:是)?(?:什么时候|是哪天|几月几[号日]|还有多久)", t)
        if m:
            nm = m.group(1)
            for y in range(now.year, now.year + 3):
                for key, val in LUNAR_FESTIVALS.items():
                    if key.startswith(str(y)) and val == nm:
                        mmdd = key[5:]
                        parts = mmdd.split("-")
                        return nm + "是" + str(y) + "年" + str(int(parts[0])) + "月" + str(int(parts[1])) + "日"
                for (mo, dy), val in FIXED_FESTIVALS.items():
                    if val == nm or (nm.endswith("节") and val == nm):
                        return nm + "是" + str(mo) + "月" + str(dy) + "日"
            return None

        return None

    def weather_answer(self, city):
        cache = getattr(self, "_wcache", None)
        if cache is None:
            cache = self._wcache = {}
        hit = cache.get(city)
        if hit and time.time() - hit[0] < 600:
            return hit[1]
        ans = weather_text(city)
        if not ans:
            return "天气服务这会儿没连上，" + city + "的天气等会儿再问我～"
        cache[city] = (time.time(), ans)
        return ans

    def quick_reply(self, text, only_rules=False):
        """高频寒暄/群务快答：0.1s 本地命中即回；only_rules=True 时只认规则表不兜底。"""
        t = (text or "").strip()
        if not t:
            return None
        now = dt.datetime.now(TZ)
        rules = [
            (r"^(你好|哈喽|hello|hi|嗨|在吗|在不在|在么|在嘛|早上好|中午好|晚上好|早安|晚安)[呀哈喽啊!！~～。？?？\s]*$",
             ["在～今天咋样", "喊我啦？说吧，我听着", "来啦，这会儿忙不忙"], None),
            (r"^(你是谁|你是谁呀|叫什么|你是机器人吗|真人吗|什么模型|你能干嘛|你会啥|能做什么)[!！~～。\s?？]*$",
             ["陪你唠嗑的搭子呀，群里签到斗图管群规都能来", "算你朋友吧，有事直接喊"], None),
            (r"^(讲个笑话|来个笑话|逗我笑|说个段子)[!！~～。\s]*$",
             ["今天去面试，面试官问我抗压能力怎么样，我说：上周五的待办清单还在周五 😂",
              "我刚想认真点，结果奶茶先到货了…这不怪我 🐟",
              "朋友问我周末干嘛，我说：在认真研究怎么把周一拖慢一点 😂"], None),
            (r"^(夸夸我|夸我|表扬我)[!！~～。\s]*$",
             ["这股子劲儿真挺带感的，继续冲 💪", "能扛到这步已经很能打了，别低调 ✨",
              "说真的，换别人未必有你这韧性"], None),
            (r"^(谢谢|感谢|多谢|thanks|谢谢你)[!！~～。\s]*$",
             ["客气啥，喊我就来", "小事儿，别见外～", "不用谢，随时找我"], None),
            (r"^(对不起|抱歉|不好意思|sorry)[!！~～。\s]*$",
             ["没事儿，别往心里去", "这有啥，咱俩还用客气"], None),
            (r"^(晚安|睡觉了|困了|睡啦)[!！~～。\s]*$",
             ["早点睡吧，明天见 🌙", "去吧，好梦～"], None),
            (r"^(早安|早上好|起床了|起啦)[!！~～。\s]*$",
             ["早呀，先喝口水再忙 ☀️", "起来啦？今天节奏慢点也没事"], None),
            (r"^(哈哈|哈哈哈|笑死|太好笑了|搞笑|🤣|😂)[!！~～。\s]*$",
             ["这波确实逗 😂", "笑得我打字都慢了半拍", "你开心就行～"], None),
            (r"^(摸鱼|好累|累了|无聊|摆烂)[!！~～。\s]*$",
             ["歇会儿怎么了 🐟 绷太紧反而更累", "辛苦啦，先缓口气再接着弄"], None),
            (r"^(加油|冲|冲鸭|打气|继续|干完|再战)[!！~～。\s]*$",
             ["冲！这股劲别泄，干完这波就踏实了 💪",
              "稳住，一步一个脚印往前推，我给你鼓劲 ✨",
              "加了满了，放手干，等你报捷 😄"], None),
            (r"^(陪我聊|聊聊天|陪聊|来聊会儿|唠唠)[!！~～。\s]*$",
             ["来呀～今天碰上啥新鲜事了", "我在，想聊啥就开个头"], None),
            (r"^(你)?(在干嘛|干嘛呢|在忙吗|忙吗|忙不忙)[!！~～。\s?？]*$",
             ["正等你喊我呢，咋啦", "没忙，你一句话我就冒出来了"], None),
            (r"^(新年快乐|元旦快乐|新年好|元旦好)[!！~～。\s]*$",
             ["新年快乐呀，今年顺顺当当 🥳", "元旦快乐～新的一年一起冲 🎉"], None),
            (r"^(吃了吗|吃饭了吗|吃了啥|吃什么|干饭|饿啦|饿了)[!！~～。\s?？]*$",
             ["还没呢，正琢磨吃啥～你呢？", "别光顾着忙，先垫两口再干活"], None),
            (r"^(几点了|现在几点|今天几号|今天星期几|周几)[!！~～。\s?？]*$",
             ["现在是 " + now.strftime("%m月%d日 %H:%M") + "，星期" + "一二三四五六日"[now.weekday()]], None),
            (r"^(晚安|拜拜|再见|先下了|溜了|撤了)[!！~～。\s]*$",
             ["回头再聊 👋", "去吧，我在这儿等你"], None),
            (r"^(好耶|太棒了|nice|牛|厉害|绝了|可以啊)[!！~～。\s]*$",
             ["漂亮！这波干得利索 ✨", "可以啊，继续这个势头 💪"], None),
            (r"^(啊|啊？|啥|啥？|真的吗|不会吧|卧槽|我去)[!！~～。\s?？]*$",
             ["啊？我也愣了一下 😂 然后呢？", "真的假的～快说说细节！", "这信息量有点大，慢慢讲"], None),
        ]
        for pattern, answers, kw in rules:
            if re.search(pattern, t, re.I):
                return random.choice(answers), kw

        # 规则表没命中就交给模型；不再有「然后呢我听着」式糊弄兜底——
        # 答非所问比沉默更伤人，模型挂掉走 honest_fallback 老实承认
        return None

    # ── 主动关心 / 主动祝福 ──
    def proactive_loop(self):
        if not PROACTIVE_ON:
            return
        while True:
            try:
                now = dt.datetime.now(TZ)
                if now.hour >= 10:
                    with LOCK:
                        moods = [(oid, dict(p.get("mood") or {}))
                                 for oid, p in self.mem.db["profiles"].items()
                                 if p.get("mood") and p["mood"].get("day") == yesterday()
                                 and not float(p.get("muted_until") or 0) > time.time()]
                    for oid, mood in moods:
                        if self.mem.is_muted(oid) or not self.mem.proactive_mark("mood:" + oid):
                            continue
                        txt = "昨天你说「" + str(mood.get("text") or "不太开心")[:26] + "」，后来好点没呀？我记着呢 🙂"
                        ok = self.send_text("c2c", oid, txt)
                        log("PROACTIVE mood oid=" + oid[:8] + " ok=" + str(ok))
                        if ok:
                            self.mem.append("c2c:" + oid, "bot", txt)
                            with LOCK:
                                self.mem.profile(oid)["mood"] = None
                                self.mem.dirty = True
                    targets = [("c2c", x) for x in self.mem.c2c_targets()] + \
                              [("group", x) for x in self.mem.group_targets()]
                    for scope, target in targets:
                        if scope == "c2c" and self.mem.is_muted(target):
                            continue
                        if scope == "group":
                            # 冷场捞人：群里两个多小时没人说话、今天还没主动开过话题，
                            # 就照最近聊过的内容自然抛个话头（自己决定啥时候说话，不等被 @）
                            all_key = "group:" + target + ":all"
                            lst = self.mem.history(all_key, 1)
                            idle_min = (time.time() - float((lst[-1].get("t") or 0) if lst else 0)) / 60.0
                            if idle_min > 150 and self.mem.proactive_mark("topic:" + target):
                                tail = [x for x in self.mem.history(all_key, 6) if x.get("r") == "user"]
                                topic = " / ".join(str(x["c"])[:28] for x in tail[-2:])
                                txt = ""
                                if topic:
                                    try:
                                        txt = model_reply(
                                            [{"role": "user", "content": "群里刚没人说话了，之前聊过：" + topic +
                                              "。你像群里老朋友一样自然开个话头把话题捞回来，短句口语，别@谁别列点"}],
                                            system="你是QQ群里的老朋友，主动开话题，短句口语30字内，像随口冒一句，别客服腔。",
                                            fallback="", max_chars=60)
                                    except Exception as e:
                                        log("TOPIC MODEL ERR " + type(e).__name__)
                                if not txt:
                                    txt = random.choice([
                                        "人呢人呢，都跑哪去了 😄", "群里好安静，出来冒个泡～",
                                        "无聊了，谁来说点今天的破事 😂",
                                    ])
                                ok = self.send_text(scope, target, txt)
                                log("PROACTIVE topic group=" + target[:8] + " ok=" + str(ok))
                                if ok:
                                    self.mem.append(all_key, "bot", txt)
                                    self._mark_chatter("group:" + target + ":x")
                        if not self.mem.proactive_mark("daily:" + scope + ":" + target, today()):
                            continue
                        txt = None
                        if (now.month, now.day) == (1, 1):
                            txt = random.choice(["新年快乐呀～今天有啥安排 🥳", "元旦快乐！新的一年先给自己放个假吧 🎉"])
                        elif 11 <= now.hour <= 12:
                            txt = random.choice(["中午啦，记得吃饭别光忙着 😄", "到饭点了，今天吃点啥呀～"])
                        elif 19 <= now.hour <= 21:
                            txt = random.choice(["晚上好呀～今天累不累 😄", "摸鱼结束没？来随便聊两句～"])
                        if txt:
                            ok = self.send_text(scope, target, txt)
                            log("PROACTIVE " + scope + " target=" + target[:8] + " ok=" + str(ok))
                            if ok:
                                self.mem.append(scope + ":" + target, "bot", txt)
                self.mem.flush()
            except Exception as e:
                log("PROACTIVE ERR " + type(e).__name__ + " " + str(e)[:100])
            time.sleep(600)

    def run(self):
        self.setup_menu()
        log("BOT READY fast=" + MODEL_FAST_NAME + " deep=" + MODEL_DEEP_NAME +
            " bind=" + QQ_BIND_ORIGIN + (" cloud=" + CLOUD_MODEL if CLOUD_MODEL else "") +
            (" vlm=" + VLM_MODEL if VLM_MODEL else ""))
        for fn in (self.proactive_loop, self.auth_poll_loop, STICKERS.collect):
            if fn == STICKERS.collect and not COLLECT_ON:
                continue
            if fn == self.proactive_loop and not PROACTIVE_ON:
                continue
            t = threading.Thread(target=fn)
            t.daemon = True
            t.start()
        backoff = 3
        pool = concurrent.futures.ThreadPoolExecutor(max_workers=4)
        while True:
            ws = None
            try:
                ws = WS(GATEWAY_URL).connect()
                wop, data = ws.recv_frame(15)
                if wop != 1:
                    raise IOError("expected WS text frame, got " + str(wop))
                hello = json.loads(data.decode("utf-8"))
                if hello.get("op") != 10:
                    raise IOError("expected QQ HELLO op=10, got " + str(hello.get("op")))
                interval = float((hello.get("d") or {}).get("heartbeat_interval", 41250))
                ws.send_text(json.dumps({
                    "op": 2,
                    "d": {"token": "QQBot " + self.token(), "intents": INTENTS, "shard": [0, 1]},
                }))
                last_hb = time.time()
                seq = None
                log("GATEWAY CONNECTED HELLO=" + str(int(interval)) + "ms intents=" + str(INTENTS))
                backoff = 3
                while True:
                    try:
                        wop, data = ws.recv_frame(1.0)
                    except socket.timeout:
                        if time.time() - last_hb >= interval / 1000.0:
                            ws.send_text(json.dumps({"op": 1, "d": seq}))
                            last_hb = time.time()
                        continue
                    if wop == 8:
                        log("GATEWAY CLOSE frame")
                        break
                    if wop == 9:
                        ws.send_frame(10, data)
                        continue
                    if wop != 1:
                        continue
                    pkt = json.loads(data.decode("utf-8"))
                    qop = pkt.get("op")
                    if qop == 7 or qop == 9:
                        log("GATEWAY RECONNECT requested op=" + str(qop))
                        break
                    if qop == 10:
                        interval = float((pkt.get("d") or {}).get("heartbeat_interval", 41250))
                        last_hb = time.time()
                        continue
                    if qop == 11:
                        continue
                    if qop != 0:
                        continue
                    seq = pkt.get("s", seq)
                    ev_type = pkt.get("t") or ""
                    d = pkt.get("d") or {}
                    if ev_type == "READY":
                        log("READY")
                        continue
                    pool.submit(self.safe_handle, ev_type, d)
            except Exception as e:
                log("GATEWAY ERR " + type(e).__name__ + " " + str(e)[:120])
            finally:
                if ws:
                    ws.close()
            log("RECONNECT in " + str(backoff) + "s")
            time.sleep(backoff)
            backoff = min(backoff * 2, 30)

    def safe_handle(self, ev_type, d):
        try:
            self.handle_event(ev_type, d)
            self.mem.flush()
        except Exception as e:
            log("HANDLE ERR " + type(e).__name__ + " " + str(e)[:120])


def extract_quote(d):
    """从事件体抽引用消息正文：msg_elements 里 message_type=103 的元素，
    其嵌套 msg_elements[0].content 是被引用的正文；失败返回空串。"""
    try:
        for el in (d.get("msg_elements") or []):
            if int(el.get("message_type") or 0) == 103:
                sub = el.get("msg_elements") or []
                if sub:
                    q = str(sub[0].get("content") or "").strip()
                else:
                    q = str(el.get("content") or "").strip()
                if q:
                    return q[:80]
    except Exception:
        pass
    return ""


def msgid_safe(msg_id):
    return str(msg_id or "")


def main():
    cfg = load_json(CONF_PATH, {})
    qq = cfg.get("channels", {}).get("qq") if "channels" in cfg else cfg
    if not qq or not qq.get("app_id") or not qq.get("app_secret"):
        raise SystemExit("QQ credentials missing: " + CONF_PATH)
    Bot({"channels": {"qq": qq}}).run()


if __name__ == "__main__":
    main()
