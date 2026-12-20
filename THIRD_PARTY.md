# Сторонние компоненты и лицензии

| Компонент | Версия / источник | Лицензия | Примечание |
|---|---|---|---|
| GigaAM‑v4 (CTC E2E ONNX, INT8, оптимизированный граф) | `ai-sage/GigaAM-v4`, экспорт и упаковка из Такта (ИП владельца) | MIT (© SberDevices / ai-sage) | Веса в APK; SHA‑256 проверяются при сборке и установке |
| GigaAM VAD ONNX | `istupakov/gigaam-vad-onnx` | MIT | 8 МБ, в APK; текст лицензии — [docs/LICENSE-GigaAM-VAD.txt](docs/LICENSE-GigaAM-VAD.txt) |
| Gemma 4 E2B IT (`.litertlm`) | `litert-community/gemma-4-E2B-it-litert-lm` | Apache‑2.0 (© Google) | Отдельная загрузка/импорт, в APK не входит |
| LiteRT‑LM Android | `com.google.ai.edge.litertlm:litertlm-android:0.21.0` | Apache‑2.0 | Локальный инференс Gemma 4 E2B: CPU (по умолчанию, MTP) или GPU OpenCL (опция) |
| ONNX Runtime Android | `com.microsoft.onnxruntime:onnxruntime-android:1.31.0` | MIT | CPU EP, телеметрия отключена |
| FFmpegKit maintained fork (audio) | `dev.ffmpegkit-maintained:ffmpeg-kit-audio:8.1.9` | LGPL‑3.0 | Без GPL‑компонентов; исходники форка — github.com/ffmpegkit-maintained/ffmpeg |
| yt‑dlp / yt‑dlp‑android | `dev.ffmpegkit-maintained:yt-dlp-android:2.0.2` | Unlicense / MIT | Внутри Python 3.13 (Chaquopy) и certifi |
| Jetpack Compose, Material 3, AndroidX Core/Activity | Compose BOM 2025.01.01, activity‑compose 1.10.1, core‑ktx 1.15.0 | Apache‑2.0 | UI |
| Kotlin, kotlinx.coroutines | 2.4.20 / 1.9.0 | Apache‑2.0 | |
| CommonMark | `org.commonmark:commonmark:0.24.0` | BSD‑2‑Clause | Отображение Markdown в приложении |
| Robolectric, JUnit | 4.16.1 / 4.13.2 | MIT / EPL‑1.0 | Только тесты |

Текст лицензий GigaAM, ONNX Runtime, Python, yt‑dlp и других компонентов из APK доступен на экране «Настройки → Лицензии и компоненты» (файл `app/src/main/assets/licenses.txt` собран из релиза Такта).
