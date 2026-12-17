# Third-party components

The [MIT license](LICENSE) covers original Optimism + source and documentation. This inventory identifies a separate decision for anyone packaging a binary. A project license or dataset label alone cannot establish redistribution rights for a trained voice or a prebuilt native library.

## Source checkout

- The Gradle wrapper JAR and scripts come from [Gradle](https://github.com/gradle/gradle/blob/v8.7.0/LICENSE). See the bundled [Gradle notices](docs/licenses/gradle-8.7-NOTICE.txt) and [distribution licenses](docs/licenses/gradle-8.7-LICENSE.txt). The wrapper pins the distribution checksum.
- [Android dependencies](android/app/build.gradle) include AndroidX, Compose and OkHttp. Review the resolved versions, including transitive dependencies. The local Sherpa AAR is supplied by the voice preparation script.
- [Core](android/assistant-core/Cargo.lock) and [audio](android/native-audio/Cargo.lock) lockfiles identify Rust crates. The core links bundled SQLite via rusqlite. Consult [SQLite's terms](https://sqlite.org/copyright.html) and the license and notice files of each resolved crate.
- Model archives, downloaded weights and generated libraries are excluded from the source tree. The scripts fetch them directly from their publishers. Downloading an asset does not transfer its license to the app.

## Build-time downloads

| Component | Provenance and review notes |
| --- | --- |
| Sherpa-ONNX Android 1.12.20 | [Source license](https://github.com/k2-fsa/sherpa-onnx/blob/v1.12.20/LICENSE) is Apache 2.0. Audit the actual AAR, ONNX Runtime ([MIT](https://github.com/microsoft/onnxruntime/blob/main/LICENSE)), phonemizer and other linked native code separately. |
| GigaSpeech Zipformer 3.3M, 2024-01-01 | [Model release](https://github.com/k2-fsa/sherpa-onnx/releases/tag/kws-models). The archive README identifies Apache 2.0. Preparation selects the tokenizer and ONNX files. Retain upstream notices for distribution. |
| Lessac US English low, INT8 | [Piper card](https://huggingface.co/rhasspy/piper-voices/blob/main/en/en_US/lessac/low/MODEL_CARD) links to [Blizzard 2013 Lessac data](https://www.cstr.ed.ac.uk/projects/blizzard/2013/lessac_blizzard2013/). The data publisher describes non-commercial research restrictions. Confirm the scope for the actual trained voice with the rights holder or replace it with a cleared voice before distributing. |
| eSpeak NG | Preparation includes `espeak-ng-data`. Check individual data notices, [GPL terms](https://github.com/espeak-ng/espeak-ng/blob/master/COPYING), and the [upstream dependency discussion](https://github.com/k2-fsa/sherpa-onnx/issues/3731). Confirm which components are in the pinned native build and address any corresponding-source obligations. |
| Potion Base 4M | [Model card](https://huggingface.co/minishlab/potion-base-4M) identifies MIT. The [memory script](android/prepare_memory.py) pins the revision and converts floats to row-scaled int8 weights. Retain the applicable notices for the model and vocabulary. |

The [voice script](android/prepare_voice.py) records archive filenames and checksums. The downloaded voice card is at `android/app/voice/assets/piper/MODEL_CARD`. Retain the exact inputs and associated terms for each release.

## Optional device downloads

[OfflineAsrModelManager](android/app/src/main/java/com/ayaf/personalassistant/voice/audio/OfflineAsrModelManager.kt) retrieves converted models when requested. NVIDIA lists [Canary 180M Flash](https://huggingface.co/nvidia/canary-180m-flash) and [Parakeet TDT 0.6B v2](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v2) under CC BY 4.0. Check the exact [Canary conversion](https://huggingface.co/csukuangfj/sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8) and [Parakeet conversion](https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8), attribution, version and modifications before mirroring files. These optional files are separate from the bundled recognizer.

## Binary release status

**Redistribution review is open.** The source workflow builds APKs for verification and does not publish them. Before shipping binaries, resolve the Lessac and native-library questions, assemble the complete license and notice bundle for actual inputs, verify it reaches recipients, and follow the [release checklist](docs/releasing.md).
