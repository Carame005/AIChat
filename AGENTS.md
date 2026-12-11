# AGENTS.md — CaramelAI

App Android de roleplay (`CaramelAI/`) que habla por HTTP/SSE con un **llama-server** local en el PC (`server/`, puerto **8081**). Modelos GGUF en router mode (Chaos Q4/Q5, Reforged Q5). Memoria larga vía resúmenes + `pinnedMemory`. Preferir **español** con el usuario.

La carpeta `.cursor/` (knowledge + rules) es **local** y está en `.gitignore`. Este archivo sí se versiona.

## Base de conocimiento (carga selectiva)

Lee **solo** lo necesario para la tarea:

| Archivo | Cuándo |
|---------|--------|
| `.cursor/knowledge/project.md` | Qué es el producto y qué hace |
| `.cursor/knowledge/architecture.md` | Capas, flujos, Room, servidor |
| `.cursor/knowledge/dependencies.md` | Versiones y libs |
| `.cursor/knowledge/decisions.md` | ADRs antes de redesign |
| `.cursor/knowledge/changelog.md` | Historia; actualizar tras cambios grandes |

Reglas en `.cursor/rules/` refuerzan cuándo abrir cada doc (globs por área). No incrustes toda la base en el contexto.

## Flujo de trabajo del agente

1. Consultar el doc relevante **antes** de modificar.
2. No inventar; marcar desconocido si no hay fuente en repo.
3. Tras cambios arquitectónicos/técnicos: actualizar knowledge + viñeta en `changelog.md`; no duplicar entre archivos.
4. No tocar código fuente cuando la tarea sea solo documentación.

## Comandos útiles

```bat
cd CaramelAI
gradlew.bat :app:assembleDebug
gradlew.bat :app:testDebugUnitTest
```

Servidor LLM (PC):

```bat
Iniciar CaramelAI Server.bat
```

o `server\Iniciar-Servidor.bat` / `server\start-server.bat`.

Health: `curl http://127.0.0.1:8081/health` (API key default `caramel-local-key`).

Setup humano completo: `README.md` y `server/README.md`.
