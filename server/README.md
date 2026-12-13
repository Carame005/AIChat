# CaramelAI — local LLM server

Android talks to **llama-server** (OpenAI-compatible HTTP) on your PC in **router mode**: the app picks which GGUF to load via the `model` field.

## Models

- **Chaos-Unknown-12b** — [Vortex5/Chaos-Unknown-12b](https://huggingface.co/Vortex5/Chaos-Unknown-12b) (Mistral 12B merge)
  - GGUF: [mradermacher/Chaos-Unknown-12b-GGUF](https://huggingface.co/mradermacher/Chaos-Unknown-12b-GGUF)
  - **Q4_K_M** — `download-model.bat`
  - **Q5_K_M** — `download-model-q5.bat`
- **Reforged-Memories-12B** — [Sorihon/Reforged-Memories-12B](https://huggingface.co/Sorihon/Reforged-Memories-12B)
  - GGUF: [mradermacher/Reforged-Memories-12B-GGUF](https://huggingface.co/mradermacher/Reforged-Memories-12B-GGUF)
  - **Q5_K_M** — `download-model-reforged-q5.bat`
- Chat template: Chaos uses Mistral Instruct, Reforged uses ChatML; `--jinja` uses the template embedded in each GGUF

## Minimum specs (Q4 / Q5 / Reforged Q5)

Default in this repo: server **-c 12288**, **-np 2** with **--kv-unified** (chat + summary). App prompt budget stays **8192** with a **512-token safety margin** (effective ~7680 before `maxTokens`). Raise `-c` to **14336** in `start-server.bat` if you have spare VRAM and long-chat summaries still fail.

### Alternate server configs (benchmark before switching)

Do **not** change production defaults until `bench-replay.ps1` + `bench-monitor.ps1` compare TTFT / pp / VRAM / fold failures on your GPU.

| Label | Flags | Intent |
|-------|--------|--------|
| **A (default)** | `-c 12288 -np 2 --kv-unified -b 2048 -ub 1024` | Chat slot 0 + summary slot 1, shared KV pool |
| **B** | `-c 10240 -np 1` (no unified) | Serialize on one slot; app must omit `id_slot=1` or map summary to 0 |
| **C** | `-c 16384 -np 2` (no unified) | ~8192 tokens per slot, isolated KV; more VRAM |
| **3050** | `set PROFILE=3050` then start (`-c 8192`, smaller batches) | Laptop 4 GB VRAM; pair with app contextSize **6144** + Chaos **Q4** |

Helpers: `bench-monitor.ps1` (CSV health/slots/VRAM), `bench-replay.ps1` (synthetic chat+summary).

### Slow late-chat turns (KV / prefill)

On hybrid offload (e.g. RTX 3050 4 GB + 12B Q4), prompt eval dominates once the live window is full. The app keeps a **stable history prefix** (block eviction + memory right after system) so `cache_prompt` can reuse KV between turns. Confirm with app logs:

- `prompt.build` → `prefixStable=true`, `firstKeptId` unchanged across turns
- `sse.done` → `cacheHit` near 1.0 and low `freshN` on incremental turns; a fold/block drop resets the cache once

If `tg` (tokens/s) collapses at 5–7k context and the server log shows Flash Attention disabled (layer 0 on CPU), try `set KV_QUANT=` (f16 KV, more VRAM) and re-run `bench-replay.ps1`. Raise `LOG_VERBOSITY` to `3` if prompt eval timings are missing from `logs\llama-server.log`.

### GPU layers after a reload (`-fit` / `NGL=auto`)

On a 4 GB card, `-ngl auto` + `-fit` pick how many layers stay on GPU from **free VRAM at load time**. After a pause, a model switch, or other apps using the GPU, a reload can land fewer layers on CUDA and `pp`/`tg` drop even on short prompts. Check `logs\llama-server-console.log` (and `nvidia-smi`) after the next load: GPU-layer count should match a healthy start. Close NVIDIA Share overlay, Oculus/`OVRServer`, Android emulators, and other CUDA apps before starting the server.

| | **Q4_K_M** (~7.5 GB) | **Q5_K_M** (~8.7 GB) | **Reforged Q5_K_M** (~8.7 GB) |
|---|---|---|---|
| Minimum usable VRAM | ~6 GB (partial offload) | ~10 GB (partial offload) | ~10 GB (partial offload) |
| Comfortable VRAM | 8–12 GB | **12 GB** | **12 GB** |
| System RAM | 16 GB min (32 GB better if CPU holds layers) | **32 GB** recommended | **32 GB** recommended |
| Example machines | Laptop 8–12 GB VRAM; 3050 4 GB = slow hybrid | Desktop RTX 3060 12 GB + strong CPU | Desktop RTX 3060 12 GB + strong CPU |

CUDA must actually initialize (matching Windows CUDA build + cudart + driver). Otherwise everything stays on CPU/RAM.

## Setup

1. Install the Hugging Face CLI if needed:
   ```bat
   pip install -U "huggingface_hub[cli]"
   ```
2. Download the models you want:
   ```bat
   download-model.bat
   download-model-q5.bat
   download-model-reforged-q5.bat
   ```
3. Put a **CUDA** Windows llama.cpp build here with matching **cudart** DLLs  
   ([releases](https://github.com/ggml-org/llama.cpp/releases)):
   - Driver CUDA 12.x → `win-cuda-12.4` + `cudart-...-cuda-12.4`
   - Driver CUDA 13.x → `win-cuda-13.5` + `cudart-...-cuda-13.5`
4. Allow inbound TCP **8081** and **8082** on the **Private** firewall profile only  
   (8081 = llama-server, 8082 = Android log receiver).
5. Start:
   ```bat
   start-server.bat
   ```

Default API key: `caramel-local-key`  
Listen: `0.0.0.0:8081`  
Parallel: `-np 2 --kv-unified` (~0.6–1 GB extra VRAM vs `-np 1 -c 8192` on Q4)  
KV cache: quantized **q8_0** for K and V (`--cache-type-k q8_0 --cache-type-v q8_0 -fa on`), ~0.5–0.8 GB less VRAM. Set `KV_QUANT=` (empty) in `start-server.bat` to disable.

Logs: `logs\preflight.log`, `logs\llama-server.log` (`--log-file`; `LOG_VERBOSITY=2` includes prompt eval timings when the binary writes them), and `logs\llama-server-console.log` (stdout/stderr of the process — needed in router mode when `--log-file` stays empty). Previous runs rotate to `llama-server-YYYYMMDD-HHMMSS.log` / `llama-server-console-YYYYMMDD-HHMMSS.log`.

**Android app logs (auto):** `start-server.bat` also launches `caramel-log-receiver.py` on port **8082** (needs Python 3). The app tails `caramel.log` every ~15s and POSTs to `/v1/client-logs` with the same API key. Files land in `logs\android\{deviceId}.log` (one file per phone).

## App settings

- Base URL: `http://<PC-LAN-IP>:8081`
- API key: `caramel-local-key`
- Model: Chaos Q4 / Chaos Q5 / Reforged Q5 in Settings (must exist under `models\`)
- Context size: `8192` (app prompt budget). The server uses `-c 12288 --kv-unified`, and **each** slot reports `n_ctx: 12288` (verified via `/slots`), so a single request has the full window.

## Smoke tests

```bat
curl http://127.0.0.1:8081/health

curl http://127.0.0.1:8081/v1/models ^
  -H "Authorization: Bearer caramel-local-key"

curl http://127.0.0.1:8081/v1/chat/completions ^
  -H "Authorization: Bearer caramel-local-key" ^
  -H "Content-Type: application/json" ^
  -d "{\"model\":\"Chaos-Unknown-12b.Q4_K_M\",\"messages\":[{\"role\":\"user\",\"content\":\"Hi\"}],\"stream\":false}"

curl http://127.0.0.1:8081/v1/chat/completions ^
  -H "Authorization: Bearer caramel-local-key" ^
  -H "Content-Type: application/json" ^
  -d "{\"model\":\"Reforged-Memories-12B.Q5_K_M\",\"messages\":[{\"role\":\"user\",\"content\":\"Hi\"}],\"stream\":false}"
```

Router model ids are the GGUF **stem** (no `.gguf` suffix), as returned by `GET /v1/models`.

## Notes

- Keep the PC on while chatting.
- Prefer Tailscale for remote access; do not expose the LLM port publicly.
- `start-server.bat` uses `--models-max 1`: switching model in the app unloads the other quant.
- KV cache is quantized to q8_0 by default (`KV_QUANT=q8_0`); it needs flash attention (`-fa on`). If your llama.cpp build rejects `-fa on`, use `-fa`; if it rejects `--cache-type-v q8_0`, keep only `--cache-type-k q8_0`.
- First reply after a model switch can take longer while the GGUF loads.
