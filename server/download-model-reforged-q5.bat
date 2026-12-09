@echo off
REM Downloads Reforged-Memories-12B Q5_K_M GGUF for llama-server.
REM Better quality than Q4; needs more VRAM/RAM.
REM Source model: https://huggingface.co/Sorihon/Reforged-Memories-12B
REM GGUF quant:   https://huggingface.co/mradermacher/Reforged-Memories-12B-GGUF

setlocal
cd /d "%~dp0"
if not exist "models" mkdir models

where hf >nul 2>&1
if errorlevel 1 (
    echo Hugging Face CLI "hf" not found.
    echo Install with:  pip install -U "huggingface_hub[cli]"
    echo Then re-run this script.
    exit /b 1
)

echo Downloading Reforged-Memories-12B.Q5_K_M.gguf into server\models ...
echo This is ~8.7 GB; resume is supported if interrupted.
echo.

hf download mradermacher/Reforged-Memories-12B-GGUF Reforged-Memories-12B.Q5_K_M.gguf --local-dir models

if errorlevel 1 (
    echo Download failed.
    exit /b 1
)

echo.
echo Done. Model path:
echo   %~dp0models\Reforged-Memories-12B.Q5_K_M.gguf
echo Run start-server.bat next. Pick this model from the CaramelAI app settings.
endlocal
