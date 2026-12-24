#!/usr/bin/env bash
# agent_runner.sh — Autonomous Execution & Anti-Hallucination Reporter (Termux / Linux)
# v2: configurable output limits + truncation transparency (2-Beat rule)
set -u

# ============================================================
# CONFIG — override via env, e.g.:
#   MAX_OUTPUT_LINES=50000 HEAD_LINES=100 ./agent_runner.sh
# ============================================================
PROJECT_DIR="${PWD}"
LOG_DIR="${PROJECT_DIR}/.agent_logs"
FEEDBACK_FILE="${LOG_DIR}/last_feedback.txt"
CMD_FILE="${LOG_DIR}/last_command.sh"
mkdir -p "${LOG_DIR}"

MAX_OUTPUT_LINES="${MAX_OUTPUT_LINES:-10000}"   # report me output ki max lines
HEAD_LINES="${HEAD_LINES:-100}"                 # >0 => truncation par head bhi dikhe
MAX_TREE_ENTRIES="${MAX_TREE_ENTRIES:-2000}"    # file tree cap
MAX_STUB_LINES="${MAX_STUB_LINES:-100}"         # TODO/stub marker cap

# sanity: non-numeric env ko default par gira do
case "${MAX_OUTPUT_LINES}" in ''|*[!0-9]*) MAX_OUTPUT_LINES=10000 ;; esac
case "${HEAD_LINES}"       in ''|*[!0-9]*) HEAD_LINES=100 ;; esac
case "${MAX_TREE_ENTRIES}" in ''|*[!0-9]*) MAX_TREE_ENTRIES=2000 ;; esac
case "${MAX_STUB_LINES}"   in ''|*[!0-9]*) MAX_STUB_LINES=100 ;; esac

echo "========================================================"
echo " Agentic Runner Active in: ${PROJECT_DIR}"
echo " Output limit: ${MAX_OUTPUT_LINES} lines (head ${HEAD_LINES})"
echo " Paste AI bash script below, then type 'RUN' on a new line."
echo " Type 'EXIT' to quit."
echo "========================================================"

while true; do
    echo ""
    echo ">>> [BEAT 1] Waiting for AI script (end with 'RUN' on its own line):"
    : > "${CMD_FILE}"
    FIRST_LINE=1

    while IFS= read -r line; do
        if [[ "${FIRST_LINE}" -eq 1 && "${line}" == "EXIT" ]]; then
            echo "Exiting Agentic Runner."
            exit 0
        fi
        FIRST_LINE=0
        if [[ "${line}" == "RUN" ]]; then
            break
        fi
        printf '%s\n' "${line}" >> "${CMD_FILE}"
    done

    # Empty script guard
    if [[ ! -s "${CMD_FILE}" ]]; then
        echo "[SKIP] Empty script. Paste something or type EXIT."
        continue
    fi

    # Workspace Safety Guard: block catastrophic outside-project commands
    if grep -Eq '(rm[[:space:]]+-rf[[:space:]]+(/|~|\$HOME|\.\.)|mkfs\.|dd[[:space:]]+if=|:\(\)\{)' "${CMD_FILE}"; then
        echo "[BLOCKED] Dangerous system-wide command detected. Refused to run."
        cat <<EOF > "${FEEDBACK_FILE}"
=== AGENT EXECUTION REPORT ===
[RUNNER_STATUS]: BLOCKED_DANGEROUS_COMMAND
Reason: Command attempted destructive operation outside workspace (${PROJECT_DIR}).
Rewrite the command strictly inside the current project directory.
=== END REPORT ===
EOF
        cat "${FEEDBACK_FILE}"
        continue
    fi

    echo ">>> [BEAT 2] Executing inside ${PROJECT_DIR}..."
    START_TS=$(date +%s)

    # Execute AI script and capture combined stdout + stderr
    OUTPUT_LOG="${LOG_DIR}/raw_output.log"
    (
        cd "${PROJECT_DIR}" || exit 1
        bash "${CMD_FILE}"
    ) > "${OUTPUT_LOG}" 2>&1
    EXIT_CODE=$?

    END_TS=$(date +%s)
    DURATION=$((END_TS - START_TS))

    # Output line count (safe for empty file)
    OUTPUT_TOTAL_LINES=$(awk 'END{print NR+0}' "${OUTPUT_LOG}")

    # Build Anti-Hallucination Ground-Truth Report
    {
        echo "=== AGENT EXECUTION REPORT ==="
        echo "EXIT_CODE: ${EXIT_CODE}"
        echo "DURATION_SEC: ${DURATION}"
        echo "WORKING_DIR: ${PROJECT_DIR}"
        echo "OUTPUT_TOTAL_LINES: ${OUTPUT_TOTAL_LINES}"
        if (( OUTPUT_TOTAL_LINES > MAX_OUTPUT_LINES )); then
            echo "OUTPUT_TRUNCATED: YES (showing last ${MAX_OUTPUT_LINES} lines)"
            echo "FULL_LOG_FILE: ${OUTPUT_LOG}"
            echo "HINT: grep/sed the FULL_LOG_FILE for missing top-of-log context."
        else
            echo "OUTPUT_TRUNCATED: NO (full output below)"
            echo "FULL_LOG_FILE: ${OUTPUT_LOG}"
        fi
        echo ""
        echo "--- COMMAND OUTPUT (STDOUT + STDERR) ---"
        if (( OUTPUT_TOTAL_LINES > MAX_OUTPUT_LINES )); then
            if (( HEAD_LINES > 0 )); then
                echo "### HEAD (first ${HEAD_LINES} lines) ###"
                head -n "${HEAD_LINES}" "${OUTPUT_LOG}"
                echo "### ... [TRUNCATED ${OUTPUT_TOTAL_LINES} lines total] ... ###"
            fi
            tail -n "${MAX_OUTPUT_LINES}" "${OUTPUT_LOG}"
        else
            cat "${OUTPUT_LOG}"
        fi
        echo ""
        echo "--- WORKSPACE FILE TREE (max ${MAX_TREE_ENTRIES} entries) ---"
        TREE_COUNT=$(find . -maxdepth 4 \
            -not -path '*/.*' \
            -not -path './__pycache__*' \
            -not -path './.venv*' \
            -not -path './node_modules*' \
            | wc -l | tr -d ' ')
        find . -maxdepth 4 \
            -not -path '*/.*' \
            -not -path './__pycache__*' \
            -not -path './.venv*' \
            -not -path './node_modules*' \
            | sort | head -n "${MAX_TREE_ENTRIES}"
        if (( TREE_COUNT > MAX_TREE_ENTRIES )); then
            echo "... [TREE TRUNCATED: ${TREE_COUNT} entries total, showing first ${MAX_TREE_ENTRIES}] ..."
        fi
        echo ""
        echo "--- EMPTY / ZERO-BYTE FILES ---"
        EMPTY_FILES=$(find . -type f -empty -not -path '*/.*' -not -path './.venv*')
        if [[ -z "${EMPTY_FILES}" ]]; then
            echo "NONE"
        else
            echo "${EMPTY_FILES}"
        fi
        echo ""
        echo "--- STUB / UNIMPLEMENTED MARKERS (TODO / NotImplementedError) ---"
        STUBS=$(grep -rnE '(TODO|FIXME|NotImplementedError|pass[[:space:]]*#[[:space:]]*stub)' \
            --exclude-dir='.git' --exclude-dir='.agent_logs' --exclude-dir='.venv' --exclude-dir='__pycache__' \
            --exclude='agent_runner.sh' . 2>/dev/null)
        if [[ -z "${STUBS}" ]]; then
            echo "NONE"
        else
            echo "${STUBS}" | head -n "${MAX_STUB_LINES}"
            STUB_TOTAL=$(printf '%s\n' "${STUBS}" | wc -l | tr -d ' ')
            if (( STUB_TOTAL > MAX_STUB_LINES )); then
                echo "... [STUBS TRUNCATED: ${STUB_TOTAL} total, showing first ${MAX_STUB_LINES}] ..."
            fi
        fi
        echo ""
        echo "--- 2-BEAT RULE ---"
        echo "BEAT 1: AI pastes a script (claim ban)."
        echo "BEAT 2: This report is ground truth. Next reply must cite EXIT_CODE / OUTPUT_TOTAL_LINES / TRUNCATED, not memory."
        echo "=== END REPORT ==="
    } > "${FEEDBACK_FILE}"

    echo ""
    cat "${FEEDBACK_FILE}"

    # Auto-copy to clipboard on Termux if termux-api is installed
    if command -v termux-clipboard-set >/dev/null 2>&1; then
        termux-clipboard-set < "${FEEDBACK_FILE}"
        echo "[Termux] Report auto-copied to clipboard. Paste directly to AI."
    else
        echo "[Saved] Copy report from: ${FEEDBACK_FILE}"
    fi
done
