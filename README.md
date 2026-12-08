# 声记 · Halna Voice Diary

端到端加密（AES-256-GCM）的个人生活语音日记、待办督促、位置天气与身体状态记录系统（Android Material Design 3 客户端 + FastAPI 加密后端 + Obsidian 同步）。

## 核心功能

- **零间断后台加密录音**：单条 `AudioRecord` 持续采集 + 400ms 重叠预录不丢字 + 硬件降噪 / 85Hz 高通滤波 + 本地 AAC/M4A 编码 + Android Keystore AES-256-GCM 落盘。
- **语音输入法文字自动补录**：通过 `AudioRecordingCallback` 感知 Android 占麦静音，仅在录音期间麦克风被输入法占用时自动捕获上屏文字并加密同步（严格排除密码框，平时手动打字不读取）。
- **声记 AI 转写与待办抽取**：对接通义千问 `qwen-audio-3.1-captioner` + `qwen3.8-flash`，自动汇总每日综合总结、待办/已办、手机应用使用时长，并同步至 Obsidian。
- **位置、天气、停留足迹与身体数据**：零 GMS 原生定位 + Open-Meteo 实时天气 + 一键标记「家 / 上班 / 吃饭 / 自定义」地点并统计每日停留时长 + Android Health Connect（运动/步数/心率/静息心率/睡眠分期）与硬件计步兜底。
- **4 位配对码一键认证**：主机运行 `vd-pair` 生成 5 分钟单次有效的 4 位配对码（输错 5 次自动作废），手机端输入即可自动填入访问令牌与 AES-256 加密密钥。
- **应用内检查升级**：通过 GitHub Releases 自动检测新版本、显示更新日志，支持应用内流式下载并唤起系统安装。

## 目录结构

- `android/` — Android (Kotlin + Jetpack Compose + Material 3) 客户端
- `backend/` — FastAPI + SQLite + AES-256-GCM 端到端加密后端服务
- `API_CONTRACT.md` — 前后端加密传输协议说明

## 快速部署后端

```bash
cd backend
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
.venv/bin/python -m voice_diary.cli init-creds
.venv/bin/uvicorn voice_diary.main:app --host 0.0.0.0 --port 8765
```

主机生成 4 位配对码（默认读取 `~/.config/halna-voice-diary.env`）：

```bash
python3 backend/scripts/vd-pair
```

## 构建 Android Release APK

```bash
cd android
gradle testReleaseUnitTest assembleRelease
```

签名密钥配置可通过环境变量或 `~/.config/halna-voice-diary-signing.env` 提供（`VD_STORE_FILE`、`VD_STORE_PASSWORD`、`VD_KEY_ALIAS`、`VD_KEY_PASSWORD`）。
