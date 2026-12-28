import fcntl
import html
import os
import re
import stat
from datetime import datetime
from pathlib import Path

from .config import SHANGHAI
from .files import atomic_write

TIMELINE = "## 🎙️ 语音时间轴"
WEEKDAYS = ("星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日")
FENCE = re.compile(r"^ {0,3}(`{3,}|~{3,})(.*)$")
HEADING = re.compile(r"^ {0,3}#{1,2}(?:[ \t]+|$)")
MARKDOWN_PUNCTUATION = re.compile(r"([!#*+\-.>\[\]_`|~\\])")


class SyncError(Exception):
    pass


def plain(value: str) -> str:
    return MARKDOWN_PUNCTUATION.sub(r"\\\1", html.escape(value, quote=False))


def compact(value: str) -> str:
    return " ".join(value.split())


def timeline_position(document: str) -> tuple[int, bool]:
    """Find the end of the voice section outside code fences."""
    fence = None
    graph_end = 0
    headings = []
    offset = 0
    for line in document.splitlines(keepends=True):
        content = line.rstrip("\r\n")
        match = FENCE.match(content)
        if fence is not None:
            marker, graph = fence
            if match and match[1][0] == marker[0] and len(match[1]) >= len(marker) and not match[2].strip():
                if graph:
                    graph_end = offset + len(line)
                fence = None
        elif match:
            language = match[2].strip().split()
            fence = (match[1], bool(language and language[0] == "contributionGraph"))
        elif HEADING.match(content):
            headings.append((offset, content.strip().rstrip("#").rstrip()))
        offset += len(line)
    if fence is not None:
        raise SyncError("Daily diary has an unclosed Markdown fence")
    for index, (position, heading) in enumerate(headings):
        if position >= graph_end and heading == TIMELINE:
            end = headings[index + 1][0] if index + 1 < len(headings) else len(document)
            return end, True
    return len(document), False


def paste(document: str, position: int, entry: str) -> str:
    before, after = document[:position], document[position:]
    separator = "" if not before or before.endswith("\n\n") else "\n" if before.endswith("\n") else "\n\n"
    suffix = "\n\n" if after else "\n"
    return before + separator + entry.rstrip("\n") + suffix + after


def replace_marked_block(document: str, rec_id: str, new_block: str, *, single_line: bool = False) -> str | None:
    """Replace an existing entry block for rec_id in-place so merged dictation windows update
    cleanly without duplicating Markdown sections."""
    end_marker = f"<!-- vd:{rec_id} -->"
    end_pos = document.find(end_marker)
    if end_pos == -1:
        return None
    end_exclusive = end_pos + len(end_marker)

    if single_line:
        line_start = document.rfind("\n", 0, end_pos)
        line_start = 0 if line_start == -1 else line_start + 1
        return document[:line_start] + new_block.rstrip("\n") + document[end_exclusive:]

    start_marker = f"<!-- vd-start:{rec_id} -->"
    start_pos = document.find(start_marker, 0, end_pos)
    if start_pos != -1:
        return document[:start_pos] + new_block.rstrip("\n") + document[end_exclusive:]

    # Backward-compatible fallback for older blocks without vd-start marker
    heading_pos = document.rfind("\n### ", 0, end_pos)
    if heading_pos != -1:
        return document[: heading_pos + 1] + new_block.rstrip("\n") + document[end_exclusive:]
    if document.startswith("### "):
        return new_block.rstrip("\n") + document[end_exclusive:]
    return None


def read_document(path: Path) -> tuple[str | None, int]:
    try:
        info = path.lstat()
    except FileNotFoundError:
        return None, 0o600
    if not stat.S_ISREG(info.st_mode):
        raise SyncError("Diary target must be a regular file")
    return path.read_bytes().decode("utf-8"), stat.S_IMODE(info.st_mode)


class Diary:
    def __init__(self, vault: Path, lock_path: Path):
        self.vault = vault
        self.lock_path = lock_path

    def sync(self, recording: dict, note: str | None) -> tuple[list[str], bool]:
        if not self.vault.is_dir():
            return [], False
        started = datetime.fromisoformat(recording["started_at"]).astimezone(SHANGHAI)
        ended = datetime.fromisoformat(recording["ended_at"]).astimezone(SHANGHAI)
        day = started.date().isoformat()
        filename = f"{day}.md"
        daily = self.vault / "日志" / f"{started.year:04d}" / f"{started.month:02d}" / filename
        halna = self.vault / "Halna" / "生活记录" / "日常记录" / filename
        start_marker = f"<!-- vd-start:{recording['id']} -->"
        marker = f"<!-- vd:{recording['id']} -->"
        summary = plain(compact(recording["summary"] or "语音记录"))
        mood, scene = (plain(compact(recording[name] or "未知")) for name in ("mood", "scene"))
        speakers = plain(compact("、".join(recording["speakers"]) or "未知"))
        transcript = recording["transcript"] or "\n".join(
            f"{segment['speaker']}：{segment['text']}" for segment in recording["segments"]
        )
        transcript_lines = "\n".join(plain(line.lstrip()) for line in transcript.splitlines())
        title = (
            f"{start_marker}\n"
            f"### {started:%H:%M} - {ended:%H:%M} · {summary}\n"
            f"> 情绪：{mood} ｜ 场景：{scene} ｜ 说话人：{speakers}"
        )
        if note:
            title += f"\n> 备注：{plain(compact(note))}"
        entry = f"{title}\n\n{transcript_lines}\n{marker}"
        excerpt = compact(transcript)
        if len(excerpt) > 160:
            excerpt = excerpt[:159] + "…"
        bullet = f"- [语音日记 {started:%H:%M}] （{scene}/{mood}）{summary}"
        if excerpt:
            bullet += f"：{plain(excerpt)}"
        bullet += f" {marker}"

        paths = []
        fd = os.open(self.lock_path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, "r+b") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            for path, is_daily in ((daily, True), (halna, False)):
                try:
                    document, mode = read_document(path)
                    if document is None:
                        document = self.daily_template(started) if is_daily else f"# {day}\n\n"
                    if marker not in document:
                        if is_daily:
                            position, has_heading = timeline_position(document)
                            updated = paste(document, position, entry if has_heading else f"{TIMELINE}\n\n{entry}")
                        else:
                            updated = paste(document, len(document), bullet)
                        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                        atomic_write(path, updated.encode("utf-8"), mode)
                    elif recording.get("mime_type") == "text/plain":
                        replaced = replace_marked_block(
                            document,
                            recording["id"],
                            entry if is_daily else bullet,
                            single_line=not is_daily,
                        )
                        if replaced is not None and replaced != document:
                            atomic_write(path, replaced.encode("utf-8"), mode)
                except (OSError, UnicodeError, SyncError):
                    continue
                paths.append(str(path))
        return paths, len(paths) == 2

    def daily_template(self, started: datetime) -> str:
        template = self.vault / "模板" / "日记模板.md"
        return template.read_bytes().decode("utf-8").replace(
            "{{date:YYYY-MM-DD dddd}}", f"{started:%Y-%m-%d} {WEEKDAYS[started.weekday()]}"
        ).replace("{{time:HH:mm}}", f"{started:%H:%M}")

    def sync_tasks_board(self, overview: dict) -> str | None:
        if not self.vault.is_dir():
            return None
        board_path = self.vault / "Halna" / "生活记录" / "待办与状态.md"
        will_labels = {
            "want": "想做",
            "neutral": "普通",
            "reluctant": "不太想做",
            "avoiding": "在拖延",
        }
        mood_labels = {
            "strict": "严格督促",
            "annoyed": "有点生气",
            "pouty": "闹别扭中",
            "concerned": "有点担心",
            "proud": "认可",
            "calm": "平静",
        }
        lines = ["# 声记 · 待办与状态", ""]
        latest = overview.get("latest_feedback")
        if latest:
            mlabel = mood_labels.get(latest.get("mood", ""), "督促中")
            lines.append("## 哈尔娜最新督促与建议")
            lines.append(f"> 状态：**{mlabel}** ｜ {latest.get('created_at', '')[:16]}")
            lines.append("")
            lines.append(plain(latest.get("message", "")))
            lines.append("")

        lines.append("## 进行中待办")
        todos = overview.get("todos") or []
        if not todos:
            lines.append("- （暂无未完成待办）")
        else:
            for item in todos:
                w = will_labels.get(item.get("willingness", "neutral"), "普通")
                tags = [w]
                if item.get("overdue"):
                    tags.append("已逾期")
                if item.get("postpone_count", 0) > 0:
                    tags.append(f"延期{item['postpone_count']}次")
                due = f" · 截止 {item['due_at'][:16]}" if item.get("due_at") else ""
                reason = f"（{plain(compact(item['reason']))}）" if item.get("reason") else ""
                lines.append(f"- [ ] [{' / '.join(tags)}] {plain(compact(item['title']))}{due}{reason}")
        lines.append("")

        lines.append("## 最近已办")
        done = overview.get("done") or []
        if not done:
            lines.append("- （暂无已完成记录）")
        else:
            for item in done[:25]:
                when = (item.get("completed_at") or item.get("updated_at") or "")[:16]
                note = f" — {plain(compact(item['completion_note']))}" if item.get("completion_note") else ""
                lines.append(f"- [x] {plain(compact(item['title']))}（{when}）{note}")
        lines.append("")

        usage = overview.get("usage_today")
        if usage and usage.get("apps"):
            lines.append(f"## 今日手机应用使用时长（总计约 {usage.get('total_minutes', 0)} 分钟）")
            for app_item in usage["apps"][:12]:
                recent = f"（近30分钟 {app_item['recent_minutes']} 分钟）" if app_item.get("recent_minutes", 0) > 0 else ""
                lines.append(f"- {plain(compact(app_item['label']))}：{app_item['total_minutes']} 分钟{recent}")
            lines.append("")

        life = overview.get("life_today") or {}
        if isinstance(life, dict):
            cur_loc = life.get("current_location")
            weather = life.get("weather")
            place_totals = life.get("place_totals") or []
            stays = life.get("stays") or []
            if cur_loc or weather or place_totals:
                lines.append("## 今日位置与天气")
                if cur_loc:
                    loc_name = plain(compact(cur_loc.get("place_name") or "未知位置"))
                    addr = plain(compact(cur_loc.get("address") or cur_loc.get("district") or ""))
                    at_str = str(cur_loc.get("recorded_at") or "")[11:16]
                    addr_part = f"（{addr}）" if addr and addr != loc_name else ""
                    lines.append(f"- 当前位置：{loc_name}{addr_part} · 更新于 {at_str}")
                if weather:
                    cond = plain(compact(weather.get("condition") or ""))
                    temp = weather.get("temperature_c")
                    feels = weather.get("apparent_c")
                    tmin, tmax = weather.get("temp_min_c"), weather.get("temp_max_c")
                    rain = weather.get("rain_probability_pct")
                    advice = plain(compact(weather.get("advice") or ""))
                    w_parts = [p for p in [
                        f"{cond} {temp}°C" if temp is not None else cond,
                        f"体感 {feels}°C" if feels is not None else "",
                        f"今日 {tmin}~{tmax}°C" if (tmin is not None and tmax is not None) else "",
                        f"降雨概率 {rain}%" if rain is not None else "",
                        advice,
                    ] if p]
                    lines.append("- 当地天气：" + " ｜ ".join(w_parts))
                if place_totals:
                    def _fmt_min(m: int) -> str:
                        return f"{m // 60}小时{m % 60}分" if m >= 60 else f"{m}分钟"
                    summary_stays = " · ".join(
                        f"{plain(compact(p['place_name']))} {_fmt_min(int(p['total_minutes']))}"
                        for p in place_totals[:6]
                    )
                    lines.append(f"- 今日停留统计：{summary_stays}")
                if stays:
                    recent_stays = " → ".join(
                        f"{plain(compact(s['place_name']))}({str(s.get('started_at',''))[11:16]}-{str(s.get('ended_at',''))[11:16]})"
                        for s in stays[-5:]
                    )
                    lines.append(f"- 今日轨迹：{recent_stays}")
                lines.append("")

            health = life.get("health")
            if isinstance(health, dict) and any(
                health.get(k) is not None for k in ("steps", "active_calories_kcal", "heart_rate", "sleep")
            ):
                lines.append("## 今日身体与健康")
                act_parts = []
                if health.get("steps") is not None:
                    act_parts.append(f"步数 {health['steps']} 步")
                if health.get("distance_km") is not None:
                    act_parts.append(f"距离 {health['distance_km']} km")
                if health.get("active_calories_kcal") is not None:
                    act_parts.append(f"活动消耗 {health['active_calories_kcal']} kcal")
                if health.get("active_minutes") is not None:
                    act_parts.append(f"运动 {health['active_minutes']} 分钟")
                if act_parts:
                    lines.append("- 运动与步数：" + " ｜ ".join(act_parts))
                for w in (health.get("workouts") or [])[:4]:
                    w_cal = f" · {w['calories_kcal']} kcal" if w.get("calories_kcal") is not None else ""
                    lines.append(f"- 运动记录：{plain(compact(w.get('type', '运动')))} {w.get('duration_minutes', 0)} 分钟{w_cal}")
                hr = health.get("heart_rate")
                if isinstance(hr, dict):
                    hr_parts = []
                    if hr.get("latest_bpm") is not None:
                        measured = str(hr.get("measured_at") or "")
                        label = f"{measured[5:10]} {measured[11:16]} 测得" if len(measured) >= 16 else "测量时间未知"
                        hr_parts.append(f"{label} {hr['latest_bpm']} bpm")
                    if hr.get("min_bpm") is not None and hr.get("max_bpm") is not None:
                        hr_parts.append(f"今日范围 {hr['min_bpm']}~{hr['max_bpm']} bpm")
                    if hr.get("avg_bpm") is not None:
                        hr_parts.append(f"均值 {hr['avg_bpm']} bpm")
                    if hr.get("resting_bpm") is not None:
                        hr_parts.append(f"静息 {hr['resting_bpm']} bpm")
                    if hr_parts:
                        lines.append("- 心率：" + " ｜ ".join(hr_parts))
                sl = health.get("sleep")
                if isinstance(sl, dict) and sl.get("total_minutes") is not None:
                    tm = int(sl["total_minutes"])
                    sl_parts = [f"已同步睡眠 {tm // 60}小时{tm % 60}分"]
                    if sl.get("bedtime") and sl.get("wake_time"):
                        sl_parts.append(f"{sl['bedtime'][5:10]} {sl['bedtime'][11:16]}~{sl['wake_time'][5:10]} {sl['wake_time'][11:16]}")
                    stages = []
                    if sl.get("deep_minutes") is not None:
                        stages.append(f"深睡{sl['deep_minutes']}分")
                    if sl.get("light_minutes") is not None:
                        stages.append(f"浅睡{sl['light_minutes']}分")
                    if sl.get("rem_minutes") is not None:
                        stages.append(f"REM {sl['rem_minutes']}分")
                    if stages:
                        sl_parts.append(" / ".join(stages))
                    lines.append("- 昨晚睡眠：" + " ｜ ".join(sl_parts))
                    sessions = sl.get("sessions") or []
                    if isinstance(sessions, list) and len(sessions) >= 2:
                        seg_parts = []
                        for seg in sessions[:6]:
                            if not isinstance(seg, dict):
                                continue
                            stm = int(seg.get("total_minutes") or 0)
                            b = str(seg.get("bedtime") or "")
                            w = str(seg.get("wake_time") or "")
                            span = f"{b[11:16]}~{w[11:16]}" if len(b) >= 16 and len(w) >= 16 else "-"
                            seg_parts.append(f"{span}({stm // 60}h{stm % 60:02d}m)")
                        if seg_parts:
                            lines.append("- 睡眠分段：" + " ； ".join(seg_parts))
                lines.append("")

            history_14 = life.get("health_history") or overview.get("health_history_30d") or []
            if isinstance(history_14, list) and history_14:
                lines.extend(self._format_health_history_table(history_14[:14], title="## 近期心率与睡眠表（最近 14 天）"))
                lines.append("- 完整 30 天历史与今日心率明细见：`Halna/生活记录/健康与睡眠历史.md`")
                lines.append("")

        open_clrs = overview.get("open_clarifications") or []
        if open_clrs:
            lines.append("## ❓ 语音没说清 · 待回头确认")
            for clr in open_clrs[:15]:
                q = plain(compact(clr.get("question") or ""))
                quote = plain(compact(clr.get("quote") or ""))
                dt = clr.get("local_date") or ""
                if quote:
                    lines.append(f"- [ ] [{dt}] {q}（原话：「{quote}」）")
                else:
                    lines.append(f"- [ ] [{dt}] {q}")
            lines.append("")

        fd = os.open(self.lock_path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, "r+b") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            board_path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
            atomic_write(board_path, "\n".join(lines).encode("utf-8"), 0o600)
            history_30 = overview.get("health_history_30d") or (life.get("health_history") if isinstance(life, dict) else None) or []
            today_health = life.get("health") if isinstance(life, dict) else None
            if isinstance(history_30, list) and (history_30 or isinstance(today_health, dict)):
                history_path = self.vault / "Halna" / "生活记录" / "健康与睡眠历史.md"
                synced_at = datetime.now(SHANGHAI).strftime("%Y-%m-%d %H:%M")
                history_md = self._render_health_history_doc(history_30, today_health, synced_at)
                atomic_write(history_path, history_md.encode("utf-8"), 0o600)
        return str(board_path)

    @staticmethod
    def _fmt_duration(minutes: int | None) -> str:
        if minutes is None:
            return "-"
        m = max(0, int(minutes))
        return f"{m // 60}h{m % 60:02d}m"

    def _format_health_history_table(self, history: list[dict], *, title: str) -> list[str]:
        out = [
            title,
            "",
            "| 日期 | 心率最新 | 心率范围 | 均值/静息 | 睡眠总计 | 入睡~醒来 | 深/浅/REM | 步数 |",
            "|---|---|---|---|---|---|---|---|",
        ]
        for row in history:
            if not isinstance(row, dict):
                continue
            dt = str(row.get("date") or "")[:10] or "-"
            hr = row.get("heart_rate") if isinstance(row.get("heart_rate"), dict) else {}
            sl = row.get("sleep") if isinstance(row.get("sleep"), dict) else {}
            if hr.get("latest_bpm") is not None:
                m_at = str(hr.get("measured_at") or "")
                hm = f" ({m_at[11:16]})" if len(m_at) >= 16 else ""
                hr_latest = f"{hr['latest_bpm']}{hm}"
            else:
                hr_latest = "-"
            hr_range = (
                f"{hr['min_bpm']}~{hr['max_bpm']}"
                if hr.get("min_bpm") is not None and hr.get("max_bpm") is not None
                else "-"
            )
            avg_s = str(hr["avg_bpm"]) if hr.get("avg_bpm") is not None else "-"
            rest_s = str(hr["resting_bpm"]) if hr.get("resting_bpm") is not None else "-"
            hr_avg_rest = "-" if avg_s == "-" and rest_s == "-" else f"{avg_s}/{rest_s}"

            sl_total = self._fmt_duration(sl.get("total_minutes")) if sl.get("total_minutes") is not None else "-"
            b = str(sl.get("bedtime") or "")
            w = str(sl.get("wake_time") or "")
            sl_span = f"{b[11:16]}~{w[11:16]}" if len(b) >= 16 and len(w) >= 16 else "-"
            if any(sl.get(k) is not None for k in ("deep_minutes", "light_minutes", "rem_minutes")):
                d_m = sl.get("deep_minutes")
                l_m = sl.get("light_minutes")
                r_m = sl.get("rem_minutes")
                sl_stages = f"{d_m if d_m is not None else '-'}/{l_m if l_m is not None else '-'}/{r_m if r_m is not None else '-'}m"
            else:
                sl_stages = "-"
            steps_s = str(row["steps"]) if row.get("steps") is not None else "-"
            out.append(f"| {dt} | {hr_latest} | {hr_range} | {hr_avg_rest} | {sl_total} | {sl_span} | {sl_stages} | {steps_s} |")
        return out

    def _render_health_history_doc(self, history: list[dict], today_health: dict | None, now_str: str) -> str:
        lines = [
            "# 健康与睡眠历史（声记自动同步）",
            "",
            f"> 最后同步：{now_str} ｜ 按日期倒序记录，供手机与 Agent 共同查阅",
            "",
        ]
        lines.extend(self._format_health_history_table(history[:30], title="## 每日心率与睡眠总表（最近 30 天）"))
        lines.append("")

        # Today's intra-day heart rate timeline if samples exist
        hr = today_health.get("heart_rate") if isinstance(today_health, dict) and isinstance(today_health.get("heart_rate"), dict) else {}
        samples = hr.get("samples") if isinstance(hr.get("samples"), list) else []
        if samples:
            today_label = str((today_health or {}).get("date") or "")[:10]
            lines.append(f"## 今日心率时间明细（{today_label}）")
            lines.append("")
            lines.append("| 时间 | 心率 (bpm) |")
            lines.append("|---|---:|")
            for pt in samples[-60:]:
                if not isinstance(pt, dict):
                    continue
                t = str(pt.get("time") or "")
                t_disp = t[11:16] if len(t) >= 16 else t
                bpm = pt.get("bpm")
                if t_disp and bpm is not None:
                    lines.append(f"| {t_disp} | {bpm} |")
            lines.append("")

        # Sleep segment details across days when available
        seg_rows = []
        for row in history[:14]:
            if not isinstance(row, dict):
                continue
            sl = row.get("sleep") if isinstance(row.get("sleep"), dict) else {}
            sessions = sl.get("sessions") if isinstance(sl.get("sessions"), list) else []
            for seg in sessions:
                if not isinstance(seg, dict):
                    continue
                dt = str(row.get("date") or "")[:10]
                b = str(seg.get("bedtime") or "")
                w = str(seg.get("wake_time") or "")
                span = f"{b[5:16].replace('T', ' ')} ~ {w[5:16].replace('T', ' ')}" if len(b) >= 16 and len(w) >= 16 else "-"
                tot = self._fmt_duration(seg.get("total_minutes"))
                st = (
                    f"{seg.get('deep_minutes') or 0}/{seg.get('light_minutes') or 0}/{seg.get('rem_minutes') or 0}m"
                    if any(seg.get(k) is not None for k in ("deep_minutes", "light_minutes", "rem_minutes"))
                    else "-"
                )
                seg_rows.append(f"| {dt} | {span} | {tot} | {st} |")
        if seg_rows:
            lines.append("## 睡眠分段明细（最近 14 天）")
            lines.append("")
            lines.append("| 统计日期 | 起止时间 | 时长 | 深/浅/REM |")
            lines.append("|---|---|---|---|")
            lines.extend(seg_rows)
            lines.append("")
        return "\n".join(lines)

    def sync_staging(self, recording: dict, note: str | None) -> tuple[list[str], bool]:
        """Store cleaned effective notes + unclear flags + collapsible raw transcript in a dedicated
        staging inbox (`Halna/生活记录/语音暂存/YYYY-MM-DD.md`) WITHOUT cluttering the main daily diary."""
        if not self.vault.is_dir():
            return [], False
        started = datetime.fromisoformat(recording["started_at"]).astimezone(SHANGHAI)
        ended = datetime.fromisoformat(recording["ended_at"]).astimezone(SHANGHAI)
        day = started.date().isoformat()
        staging = self.vault / "Halna" / "生活记录" / "语音暂存" / f"{day}.md"
        start_marker = f"<!-- vd-start:{recording['id']} -->"
        marker = f"<!-- vd:{recording['id']} -->"
        summary = plain(compact(recording.get("summary") or "语音暂存"))
        mood, scene = (plain(compact(recording.get(name) or "未知")) for name in ("mood", "scene"))
        effective_notes = [n for n in (recording.get("effective_notes") or []) if isinstance(n, str) and n.strip()]
        unclear_items = [u for u in (recording.get("unclear_items") or []) if isinstance(u, dict) and u.get("question")]
        transcript = recording.get("transcript") or "\n".join(
            f"{segment['speaker']}：{segment['text']}" for segment in (recording.get("segments") or [])
        )

        block_lines = [
            start_marker,
            f"### {started:%H:%M} - {ended:%H:%M} · {summary}",
            f"> 情绪：{mood} ｜ 场景：{scene}",
        ]
        if note:
            block_lines.append(f"> 备注：{plain(compact(note))}")
        if effective_notes:
            block_lines.append("")
            block_lines.append("**有效信息：**")
            for pt in effective_notes:
                block_lines.append(f"- {plain(compact(pt))}")
        if unclear_items:
            block_lines.append("")
            block_lines.append("**❓ 待确认 / 没说清：**")
            for u in unclear_items:
                q = plain(compact(u.get("question", "")))
                quote = plain(compact(u.get("quote", "")))
                if quote:
                    block_lines.append(f"- [ ] {q}（原话：「{quote}」）")
                else:
                    block_lines.append(f"- [ ] {q}")
        if transcript.strip():
            raw_escaped = "\n".join(plain(line.lstrip()) for line in transcript.splitlines())
            block_lines.extend([
                "",
                "<details><summary>展开原始转写（含外放备查）</summary>",
                "",
                raw_escaped,
                "",
                "</details>",
            ])
        block_lines.append(marker)
        entry = "\n".join(block_lines)

        fd = os.open(self.lock_path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, "r+b") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            try:
                document, mode = read_document(staging)
                if document is None:
                    document = f"# 语音有效信息暂存 · {day}\n\n> 实时录音仅暂存于此以便随时调取；每日 0 点自动生成去杂综合总结写入主日记。\n\n"
                if marker not in document:
                    updated = paste(document, len(document), entry)
                    staging.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                    atomic_write(staging, updated.encode("utf-8"), mode)
                elif recording.get("mime_type") == "text/plain":
                    replaced = replace_marked_block(document, recording["id"], entry, single_line=False)
                    if replaced is not None and replaced != document:
                        atomic_write(staging, replaced.encode("utf-8"), mode)
            except (OSError, UnicodeError, SyncError):
                return [], False
        return [str(staging)], True

    def sync_clarifications_board(self, clarifications: list[dict]) -> str | None:
        if not self.vault.is_dir():
            return None
        board = self.vault / "Halna" / "生活记录" / "待确认清单.md"
        lines = [
            "# ❓ 语音待确认清单",
            "",
            "> 随口一说、话说一半或指代不明的地方会自动标在这里，方便回头补充或由哈尔娜向你确认。",
            "",
        ]
        if not clarifications:
            lines.append("- （目前没有待确认的问题）")
        else:
            for item in clarifications:
                dt = item.get("local_date") or ""
                q = plain(compact(item.get("question") or ""))
                quote = plain(compact(item.get("quote") or ""))
                if quote:
                    lines.append(f"- [ ] `[{dt}]` {q} — 原话：「{quote}」")
                else:
                    lines.append(f"- [ ] `[{dt}]` {q}")
        lines.append("")
        fd = os.open(self.lock_path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, "r+b") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            board.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
            atomic_write(board, "\n".join(lines).encode("utf-8"), 0o600)
        return str(board)

    def sync_daily_summary(self, local_date: str, summary_doc: dict) -> tuple[list[str], bool]:
        """Write the midnight comprehensive daily summary into the main daily diary + Haruna daily record."""
        if not self.vault.is_dir():
            return [], False
        started = datetime.fromisoformat(f"{local_date}T23:59:00+08:00").astimezone(SHANGHAI)
        filename = f"{local_date}.md"
        daily = self.vault / "日志" / f"{started.year:04d}" / f"{started.month:02d}" / filename
        halna = self.vault / "Halna" / "生活记录" / "日常记录" / filename
        start_marker = f"<!-- vd-daily-summary-start:{local_date} -->"
        end_marker = f"<!-- vd-daily-summary-end:{local_date} -->"

        headline = plain(compact(summary_doc.get("headline") or f"{local_date} 综合总结"))
        overview = plain(compact(summary_doc.get("overview") or ""))
        stats = summary_doc.get("stats") or {}
        usage = summary_doc.get("usage") if isinstance(summary_doc.get("usage"), dict) else None
        key_points = summary_doc.get("key_points") or []
        usage_insight = summary_doc.get("usage_insight")
        todo_review = summary_doc.get("todo_review")
        follow_ups = summary_doc.get("follow_up_questions") or []
        media_note = summary_doc.get("media_note")

        rec_count = int(stats.get("recording_count") or 0)
        rec_min = stats.get("recording_minutes") or 0
        usage_min = int(stats.get("usage_total_minutes") or 0)
        usage_str = f"{usage_min // 60}小时{usage_min % 60}分" if usage_min >= 60 else f"{usage_min}分钟"

        sec = [
            start_marker,
            f"## 📊 每日综合总结 · {headline}",
            f"> 语音记录：{rec_count} 段（约 {rec_min} 分钟）｜ 手机亮屏：{usage_str} ｜ 原始备查：[[Halna/生活记录/语音暂存/{local_date}|当日语音暂存]]",
            "",
        ]
        if overview:
            sec.append(overview)
            sec.append("")
        if key_points:
            sec.append("### ✨ 去杂有效信息")
            for pt in key_points:
                sec.append(f"- {plain(compact(str(pt)))}")
            sec.append("")
        if usage and usage.get("apps"):
            sec.append(f"### 📱 手机使用时长（总计约 {usage_str}）")
            if usage_insight:
                sec.append(f"> {plain(compact(str(usage_insight)))}")
            for app_item in usage["apps"][:8]:
                m = int(app_item.get("total_minutes") or 0)
                dur = f"{m // 60}h{m % 60}m" if m >= 60 else f"{m}分钟"
                sec.append(f"- {plain(compact(str(app_item.get('label') or '')))}：{dur}")
            sec.append("")
        elif usage_insight:
            sec.append("### 📱 手机使用时长")
            sec.append(plain(compact(str(usage_insight))))
            sec.append("")
        if todo_review:
            sec.append("### ✅ 待办复盘")
            sec.append(plain(compact(str(todo_review))))
            sec.append("")
        if follow_ups:
            sec.append("### ❓ 没说清 · 回头待确认")
            for fu in follow_ups:
                if not isinstance(fu, dict) or not fu.get("question"):
                    continue
                q = plain(compact(str(fu["question"])))
                quote = plain(compact(str(fu.get("quote") or "")))
                if quote:
                    sec.append(f"- [ ] {q}（原话：「{quote}」）")
                else:
                    sec.append(f"- [ ] {q}")
            sec.append("")
        if media_note:
            sec.append(f"### 🎬 媒体/短视频痕迹\n{plain(compact(str(media_note)))}\n")
        sec.append(end_marker)
        block = "\n".join(sec)

        pattern = re.compile(rf"{re.escape(start_marker)}.*?{re.escape(end_marker)}", re.DOTALL)
        paths: list[str] = []
        fd = os.open(self.lock_path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, "r+b") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            for path, is_daily in ((daily, True), (halna, False)):
                try:
                    document, mode = read_document(path)
                    if document is None:
                        document = self.daily_template(started) if is_daily else f"# {local_date}\n\n"
                    if pattern.search(document):
                        updated = pattern.sub(lambda _: block, document, count=1)
                    else:
                        updated = paste(document, len(document), block)
                    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                    atomic_write(path, updated.encode("utf-8"), mode)
                except (OSError, UnicodeError, SyncError):
                    continue
                paths.append(str(path))
        return paths, len(paths) == 2
