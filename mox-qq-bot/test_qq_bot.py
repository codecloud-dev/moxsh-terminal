#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""qq_bot.py 行为单测：不连网、不发消息，mock 掉所有出网路径。"""
import json
import os
import sys
import types
import random

sys.path.insert(0, "/workspace/mox-qq-bot")
random.seed(7)

# 阻止真实网络：整个测试期间不调用任何会出网的函数
import urllib.request
_orig_urlopen = urllib.request.urlopen
def _no_net(*a, **kw):
    raise IOError("network disabled in test")
urllib.request.urlopen = _no_net

import importlib.util
spec = importlib.util.spec_from_file_location("qq_bot", "/workspace/mox-qq-bot/qq_bot.py")
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)

FAILS = []

def check(name, cond, detail=""):
    if cond:
        print("PASS", name)
    else:
        FAILS.append(name)
        print("FAIL", name, detail)

bot = m.Bot.__new__(m.Bot)  # 跳过 __init__（不读配置文件）
bot.mem = m.Memory("/tmp/test_memory.json")
bot._seq = {}

# ── 1. honest_fallback：疑问句绝不糊弄 ──
BAD_FUZZ = ("接着说", "我听着", "展开", "记下了", "后来咋样")
for q in ("昨天是什么节日啊?", "陈帅吗", "今天多少号", "啥意思呢", "几点了", "这是啥"):
    ans = bot.honest_fallback(q)
    check("honest_q:" + q,
          ("答不上" in ans or "不准" in ans or "超纲" in ans or "不确定" in ans
           or "怎么看" in ans or "现在是" in ans)
          and not any(b in ans for b in BAD_FUZZ),
          "got=" + ans)

for q in ("哈哈哈", "我靠"):
    ans = bot.honest_fallback(q)
    check("honest_nonq:" + q, "答不上" not in ans and "不准" not in ans, "got=" + ans)

# ── 2. quick_reply only_rules：糊弄池已删除 ──
r = bot.quick_reply("随便说点啥吧朋友", only_rules=True)
check("quick_reply_no_fallback", r is None, "got=" + str(r))
r = bot.quick_reply("在吗", only_rules=True)
check("quick_reply_hit", r is not None and r[0], "got=" + str(r))

# ── 3. 签到文本无重名 ──
c = m.Bot.handle_command(bot, "签到", "group", "gid2", "oidfresh", "mid", "千古雨夜~", "")
ans = c[0]
check("checkin_no_dup_name", ans.count("千古雨夜~") == 0, "got=" + ans)
check("checkin_content", "签到成功" in ans, "got=" + ans)

# ── 4. send_natural 连发拆条 ──
sent = []
def fake_send(scope, target, text, msg_id, msg_type=0):
    sent.append(text)
    return True
bot.send_text = fake_send
long_msg = "今天好累啊！改了一天需求。晚上还得加班。"
random.seed(42)  # 确保 split_chance 命中
for _ in range(20):
    sent.clear()
    bot.send_natural("group", "g1", long_msg, "m1")
    if len(sent) >= 2:
        break
check("send_natural_multi", len(sent) >= 2, "sent=" + json.dumps(sent, ensure_ascii=False))
# URL 绝不拆
sent.clear()
bot.send_natural("group", "g1", "点这个绑定 👉 https://mox-site.pages.dev/qq-bind?t=abc123 立刻完成", "m2")
check("send_natural_url_single", len(sent) == 1, "sent=" + json.dumps(sent, ensure_ascii=False))

# ── 5. QUESTION_RE ──
cases_true = ["陈帅吗", "昨天是什么节日啊?", "几点了", "啥意思", "他是不是傻"]
cases_false = ["我靠", "哈哈哈", "对", "签到"]
for t in cases_true:
    check("qre_true:" + t, bool(m.QUESTION_RE.search(t)))
for t in cases_false:
    check("qre_false:" + t, not m.QUESTION_RE.search(t), "matched")

# ── 6. 群插话冷却记录 ──
bot._mark_chatter("group:gid123:x")
with m.LOCK:
    ts = bot.mem.db["group_chatter"].get("gid123", 0)
check("mark_chatter", ts > 0)

# ── 7. Python 3.6 语法兼容粗查：无 3.7+ 特性 ──
src = open("/workspace/mox-qq-bot/qq_bot.py", encoding="utf-8").read()
check("no_walrus", ":=" not in src.replace("==", "").replace("!=", "").replace(">=", "").replace("<=", ""))
check("no_fstring_debug", "f'{" not in src and 'f"{q' not in src)

# ── 8. 社交互动（帅不帅）不走"说不准" ──
for q in ("陈帅吗", "我帅不帅", "好看吗", "可爱吗"):
    ans = bot.honest_fallback(q)
    check("social:" + q, "说不准" not in ans and "答不上" not in ans, "got=" + ans)

# ── 9. fact_reply：节日/时间 ──
p2 = {}
ans = bot.fact_reply("昨天是什么节日", "oid1", p2)
check("fact_festival", ans and ("元旦" in ans or "不是啥节日" in ans), "got=" + str(ans))
ans = bot.fact_reply("今天星期几", "oid1", p2)
check("fact_weekday", ans and "星期" in ans and "现在" in ans, "got=" + str(ans))
ans = bot.fact_reply("现在几点了", "oid1", p2)
check("fact_time", ans and ":" in ans, "got=" + str(ans))
ans = bot.fact_reply("明天星期几", "oid1", p2)
check("fact_tomorrow_wd", ans and "星期" in ans, "got=" + str(ans))
check("fact_none", bot.fact_reply("哈哈哈今天好开心", "oid1", p2) is None)

# ── 10. should_search 判定 ──
check("search_cmd", m.should_search("帮我查一下OpenAI最新消息"))
check("search_who", m.should_search("马斯克是谁"))
check("search_no", not m.should_search("在吗"))
check("search_no_emotion", not m.should_search("我今天好累啊"))

# ── 11. extract_quote ──
d = {"msg_elements": [{"message_type": 103, "msg_elements": [{"message_type": 0, "content": "这是被引用的原话"}]}]}
check("quote_extract", m.extract_quote(d) == "这是被引用的原话")
check("quote_none", m.extract_quote({"msg_elements": []}) == "")

