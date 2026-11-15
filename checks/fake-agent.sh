#!/usr/bin/env bash
# A stand-in agent speaking the frozen agent pipe protocol, so
# swc's supervisor is checked without a JVM. Every `query` is answered with
# one `text` line — the text the agentica stub model returns — and one `done`.
# Bash builtins only (no sed/grep on PATH needed): the VM service's PATH is
# minimal.
#
# Test hooks, by query text:
#   hang     no answer: the query stays pending (kill -9 mid-query)
#   garbage  one line that is not JSON first, then the normal answer
#   ESC      the answer carries an ESC[31m sequence and a BEL (dropped by ChatLayout)
# A `cancel` line is logged to stderr and otherwise ignored.
#
# FAKE_AGENT_LOG names a file that gets every input line. `hello` is
# answered only with FAKE_AGENT_V2=1, as a v2 harness does; without it the agent
# stays on v1, like a harness that predates the handshake.
#
# `open` is answered with the session FAKE_AGENT_SESSION (default
# s-fake), after FAKE_AGENT_OPEN_DELAY seconds if set; `attach` with `done`, or
# with the harness's `no session` error under FAKE_AGENT_REFUSE_ATTACH=1. A reply
# carries the `session` its query named. Query text `foreign`: two `text` lines
# tagged s-foreign, then the normal `done`.
#
# Query text `burst` with FAKE_AGENT_GATE set: `text one` once the file
# $FAKE_AGENT_GATE.1 exists, `text two` and `done` once $FAKE_AGENT_GATE.2 exists;
# the agent removes each file. Stderr: `burst armed` first, `burst sent` last.
#
# Query text `stream200`: 200 `text` lines (`w1 ` … `w200 `), one every
# $FAKE_AGENT_STREAM_PAUSE s (0.02), then `done`. Stderr: `stream200 armed`,
# `stream200 sent`. Its own text: `stream` is a separate arm below, and
# a `case` takes the first arm that matches.
#
# Query text `linger`: `done`, then stdout closed and 0.4 s more of life,
# exit 0. `linger-term`: the same with SIGTERM ignored and 30 s of life, so only the
# supervisor's SIGKILL ends it. `slow`: the normal answer, 1.5 s late. `pause` is a
# sleep in builtins: `read -t` on a pipe this process holds both ends of.
#
# `connectors` answers two items (anthropic/claude-code unavailable, fake/
# api-key with a fingerprint); `connect` answers `done`, and with anthropic selected
# a `query` answers `error` with `code: "login-needed"`.
#
# Query text `fail-<code>` (`no-claude`, `login-needed`, `no-credential`,
# `modeld-unavailable`, or any other lower-case code): one `error` with that `code`
# and the message `model: <code>`, no `text`, no `done`.
#
# Query text `flood`: endless `text` lines for the query's id, no
# pause, builtins only — a producer that never gives the read side `EAGAIN`.
# No `done`; the only way out is a kill.
#
# Query text `stream`: 3000 `text` deltas of 8 bytes, `pause 0.01` after
# each, then `done`. Stderr: `stream <id>` first, `stream last <id>` before the
# last delta, `stream done <id>` at the end. With FAKE_AGENT_GATE set, the last
# delta waits for the file $FAKE_AGENT_GATE.stream.
#
# `sessions` answers two items: the connection's session (`first`) and
# s-other (`other`), and s-new (`new`) once an `open` named a connector, which is
# what answers s-new. With FAKE_AGENT_V2=1 `attach` of s-other is followed by that
# session's `graph` line, as the harness's v2 connection gets it.
#
# With FAKE_AGENT_V2=1 a query answered the normal way logs its turn as
# the harness does (`User` with the query text, then `Assistant`) and the `done` is
# followed by the session's `graph` line with every turn so far. Node ids count from
# 7000, two per turn: no `LineId` of the check's transcript is one ((query << 16) |
# ordinal is 0..few for query 0 and from 65536 on). A query text other than
# letters, digits, space and `.,-` is logged as `?`, so the line stays JSON.
#
# Query text `biggraph` with FAKE_AGENT_V2=1: the normal `text` and
# `done`, then one 200 000-byte `graph` line (padded past the old 64 KiB line
# cap, under the new 4 MiB one) naming one `conversations` entry (`c-big`,
# title `big-conv`).
#
# Query text `bigcopy`: four `text` deltas of 51 200 `y` each (one agent line
# of 204 800 bytes, each delta under the 64 KiB line cap), then `done`. Builtins only.
#
# With FAKE_AGENT_V2=1 the agent keeps the bookmarks it is sent, and every
# `graph` line carries them as the harness's do (`name`, `roots`, `hash`, `created`).
# A `bookmark` line adds one (same name: replaced), an `unmark` line drops its name;
# each is answered with the session's `graph` line, nothing else.
#
# Query text `hugegraph` with FAKE_AGENT_V2=1: the normal `text` and `done`,
# then one `graph` line of at least 4 194 305 bytes (one node whose `lines` carry the
# bulk) — over LineReader.MaxGraphLine, so the reader's real "graph too long" branch
# runs instead of the headless spec alone — then a normal `graph` line proving the
# reader keeps working past it. Without FAKE_AGENT_V2 the hook is a no-op beyond the
# usual `text`/`done`.
#
# Every `graph` line names its conversation as the harness's do:
# `"conv":"c-<session>"`, one id per session. Once the connection's own session (the
# first) has a logged turn, the `graph` of any other session (s-new, s-other) lists it
# in `conversations` under that id, titled with its first query text — a stored entry
# for a conversation the window itself opened.
#
# FAKE_AGENT_DELTA=1 (with FAKE_AGENT_V2=1) is the harness's `graph-delta` for a
# `hello` that asks for it: the answer lists the feature; `open` and `attach` are followed
# by the session's whole `graph` with `"seq":n`; every whole `graph` line carries `seq`;
# a query's `graph` is `"delta":true,"base":n,"seq":n+1` with that turn's two nodes only,
# a `bookmark`/`unmark`'s the same with no node. Query text `gap` skips one `seq` first,
# so its delta's `base` is one the client never saw (the client re-`attach`es).
set -u
first="${FAKE_AGENT_SESSION:-s-fake}"
first_title=""
connector=""
nodes=""
marks=()
next_node=7000
opened_new=""
delta_on=""
graph_seq=1
seqf=""
pause() { read -r -t "$1" <> <(:); }
# The `conversations` entries of session $1's `graph`, into $stored.
stored_for() {
    stored=""
    [[ -n $first_title && $1 != "$first" ]] && stored="{\"id\":\"c-$first\",\"title\":\"$first_title\"}"
    return 0
}
graph_line() {
    local IFS=,
    stored_for "$1"
    printf '{"type":"graph","nodes":[%s],"bookmarks":[%s],"conversations":[%s],"session":"%s","conv":"c-%s"%s}\n' \
        "$nodes" "${marks[*]}" "$stored" "$1" "$1" "$seqf"
}
# Session $1's `graph` after a change: the nodes $2 alone as a delta for a
# connection that asked for `graph-delta`, else the whole line.
graph_change() {
    local IFS=,
    if [[ -z $delta_on ]]; then
        graph_line "$1"
        return
    fi
    stored_for "$1"
    printf '{"type":"graph","delta":true,"base":%s,"seq":%s,"nodes":[%s],"bookmarks":[%s],"pins":[],"conversations":[%s],"conv":"c-%s","session":"%s"}\n' \
        "$graph_seq" "$((graph_seq + 1))" "$2" "${marks[*]}" "$stored" "$1" "$1"
    graph_seq=$((graph_seq + 1))
    seqf=",\"seq\":$graph_seq"
}
reply='hello, we are not connected to an LLM yet..'
echo "fake-agent: started pid $$ tag=${FAKE_AGENT_TAG:-unset}" >&2
while IFS= read -r line; do
    [[ -n ${FAKE_AGENT_LOG:-} ]] && printf '%s\n' "$line" >> "$FAKE_AGENT_LOG"
    id=""
    [[ $line =~ \"id\":(-?[0-9]+) ]] && id="${BASH_REMATCH[1]}"
    session=""
    tag=""
    if [[ $line =~ \"session\":\"([^\"]*)\"\}$ ]]; then
        session="${BASH_REMATCH[1]}"
        tag=",\"session\":\"$session\""
    fi
    case "$line" in
        *'"type":"query"'*)
            echo "fake-agent: query $id" >&2
            if [[ $connector == anthropic ]]; then
                printf '{"type":"error","id":%s,"code":"login-needed","message":"anthropic: not available"%s}\n' "$id" "$tag"
                continue
            fi
            # Query text `fail-<code>` is answered with that `error` `code` alone.
            if [[ $line =~ \"text\":\"fail-([a-z-]+)\" ]]; then
                printf '{"type":"error","id":%s,"code":"%s","message":"model: %s"%s}\n' \
                    "$id" "${BASH_REMATCH[1]}" "${BASH_REMATCH[1]}" "$tag"
                continue
            fi
            case "$line" in
                *'"text":"hang"'*) echo "fake-agent: hanging on $id" >&2; continue ;;
                *'"text":"garbage"'*) echo 'this is not json' ;;
                *'"text":"slow"'*) pause 1.5 ;;
                *'"text":"linger"'*|*'"text":"linger-term"'*)
                    printf '{"type":"done","id":%s,"usage":{"prompt":0,"completion":0}%s}\n' "$id" "$tag"
                    exec 1>&-
                    echo "fake-agent: lingering pid $$" >&2
                    if [[ $line == *'"text":"linger-term"'* ]]; then
                        trap '' TERM
                        pause 30
                    else
                        pause 0.4
                    fi
                    exit 0
                    ;;
                *'"text":"burst"'*)
                    echo "fake-agent: burst armed $id" >&2
                    until [[ -e $FAKE_AGENT_GATE.1 ]]; do sleep 0.02; done
                    rm -f "$FAKE_AGENT_GATE.1"
                    printf '{"type":"text","id":%s,"text":"one"%s}\n' "$id" "$tag"
                    until [[ -e $FAKE_AGENT_GATE.2 ]]; do sleep 0.02; done
                    rm -f "$FAKE_AGENT_GATE.2"
                    printf '{"type":"text","id":%s,"text":"two"%s}\n' "$id" "$tag"
                    printf '{"type":"done","id":%s,"usage":{"prompt":0,"completion":0}%s}\n' "$id" "$tag"
                    echo "fake-agent: burst sent $id" >&2
                    continue
                    ;;
                *'"text":"stream200"'*)
                    echo "fake-agent: stream200 armed $id" >&2
                    for i in $(seq 1 200); do
                        printf '{"type":"text","id":%s,"text":"w%s "%s}\n' "$id" "$i" "$tag"
                        pause "${FAKE_AGENT_STREAM_PAUSE:-0.02}"
                    done
                    printf '{"type":"done","id":%s,"usage":{"prompt":0,"completion":0}%s}\n' "$id" "$tag"
                    echo "fake-agent: stream200 sent $id" >&2
                    continue
                    ;;
                *'"text":"flood"'*)
                    echo "fake-agent: flood $id" >&2
                    while :; do
                        printf '{"type":"text","id":%s,"text":"flood"%s}\n' "$id" "$tag"
                    done
                    ;;
                *'"text":"stream"'*)
                    echo "fake-agent: stream $id" >&2
                    for ((n = 1; n < 3000; n++)); do
                        printf '{"type":"text","id":%s,"text":"01234567"%s}\n' "$id" "$tag"
                        pause 0.01
                    done
                    echo "fake-agent: stream last $id" >&2
                    if [[ -n ${FAKE_AGENT_GATE:-} ]]; then
                        until [[ -e $FAKE_AGENT_GATE.stream ]]; do pause 0.02; done
                    fi
                    printf '{"type":"text","id":%s,"text":"01234567"%s}\n' "$id" "$tag"
                    printf '{"type":"done","id":%s,"usage":{"prompt":0,"completion":0}%s}\n' "$id" "$tag"
                    echo "fake-agent: stream done $id" >&2
                    continue
                    ;;
                *'"text":"foreign"'*)
                    printf '{"type":"text","id":%s,"text":"%s","session":"s-foreign"}\n' "$id" "$reply" "$id" "$reply"
                    printf '{"type":"done","id":%s,"usage":{"prompt":0,"completion":0}%s}\n' "$id" "$tag"
                    continue
                    ;;
                *'"text":"bigcopy"'*)
                    printf -v pad '%*s' 51200 ''
                    pad=${pad// /y}
                    for _ in 1 2 3 4; do
                        printf '{"type":"text","id":%s,"text":"%s"%s}\n' "$id" "$pad" "$tag"
                    done
                    printf '{"type":"done","id":%s,"usage":{"prompt":0,"completion":0}%s}\n' "$id" "$tag"
                    continue
                    ;;
                *'"text":"biggraph"'*)
                    printf '{"type":"text","id":%s,"text":"%s"%s}\n' "$id" "$reply" "$tag"
                    printf '{"type":"done","id":%s,"usage":{"prompt":0,"completion":0}%s}\n' "$id" "$tag"
                    if [[ -n ${FAKE_AGENT_V2:-} ]]; then
                        # One 200 000-byte `graph` line (between the old 64 KiB cap
                        # and the new 4 MiB one) with a `conversations` entry, padded by an
                        # extra field no reader looks at.
                        head="{\"type\":\"graph\",\"nodes\":[{\"id\":$next_node,\"role\":\"Assistant\",\"lines\":[\"big\"]}],\"conversations\":[{\"id\":\"c-big\",\"title\":\"big-conv\"}],\"session\":\"${session:-$first}\",\"conv\":\"c-${session:-$first}\"$seqf,\"pad\":\""
                        tail="\"}"
                        pad_len=$((200000 - ${#head} - ${#tail}))
                        pad=$(printf '%*s' "$pad_len" '' | tr ' ' x)
                        next_node=$((next_node + 1))
                        printf '%s%s%s\n' "$head" "$pad" "$tail"
                    fi
                    continue
                    ;;
                *'"text":"hugegraph"'*)
                    printf '{"type":"text","id":%s,"text":"%s"%s}\n' "$id" "$reply" "$tag"
                    printf '{"type":"done","id":%s,"usage":{"prompt":0,"completion":0}%s}\n' "$id" "$tag"
                    if [[ -n ${FAKE_AGENT_V2:-} ]]; then
                        # One `graph` line at or past LineReader.MaxGraphLine (4 MiB),
                        # so the reader's own cap trips for real, then a normal `graph` line
                        # (reusing the accumulated $nodes/$marks) proving it keeps reading.
                        head="{\"type\":\"graph\",\"nodes\":[{\"id\":$next_node,\"role\":\"Assistant\",\"lines\":[\""
                        tail="\"]}],\"conversations\":[],\"session\":\"${session:-$first}\",\"conv\":\"c-${session:-$first}\"$seqf}"
                        pad_len=$((4194305 - ${#head} - ${#tail}))
                        pad=$(head -c "$pad_len" /dev/zero | tr '\0' x)
                        next_node=$((next_node + 1))
                        printf '%s%s%s\n' "$head" "$pad" "$tail"
                        graph_line "${session:-${FAKE_AGENT_SESSION:-s-fake}}"
                    fi
                    continue
                    ;;
            esac
            text="$reply"
            [[ $line == *'"text":"ESC"'* ]] && text=$'\\u001b[31m'"$reply"$'\\u0007'
            printf '{"type":"text","id":%s,"text":"%s"%s}\n' "$id" "$text" "$tag"
            printf '{"type":"done","id":%s,"usage":{"prompt":0,"completion":0}%s}\n' "$id" "$tag"
            if [[ -n ${FAKE_AGENT_V2:-} ]]; then
                query=""
                [[ $line =~ \"text\":\"([^\"]*)\" ]] && query="${BASH_REMATCH[1]}"
                [[ $query =~ ^[A-Za-z0-9\ .,-]*$ ]] || query="?" # JSON-safe as is, or a text no line has
                [[ -z $first_title && ${session:-$first} == "$first" ]] && first_title="$query"
                turn="{\"id\":$next_node,\"role\":\"User\",\"parents\":[],\"pruned\":false,\"lines\":[\"$query\"]}"
                turn+=",{\"id\":$((next_node + 1)),\"role\":\"Assistant\",\"parents\":[],\"pruned\":false,\"lines\":[\"$text\"]}"
                nodes+="${nodes:+,}$turn"
                next_node=$((next_node + 2))
                [[ -n $delta_on && $query == gap ]] && graph_seq=$((graph_seq + 1))
                graph_change "${session:-${FAKE_AGENT_SESSION:-s-fake}}" "$turn"
            fi
            ;;
        *'"type":"bookmark"'*|*'"type":"unmark"'*)
            [[ -n ${FAKE_AGENT_V2:-} ]] || continue
            name=""
            roots=""
            [[ $line =~ \"name\":\"([A-Za-z0-9._-]*)\" ]] && name="${BASH_REMATCH[1]}"
            [[ $line =~ \"roots\":\[([0-9,]*)\] ]] && roots="${BASH_REMATCH[1]}"
            [[ -n $name ]] || continue
            kept=()
            for m in "${marks[@]}"; do
                [[ $m == "{\"name\":\"$name\","* ]] || kept+=("$m")
            done
            marks=("${kept[@]}")
            [[ $line == *'"type":"bookmark"'* ]] \
                && marks+=("{\"name\":\"$name\",\"roots\":[$roots],\"hash\":\"h\",\"created\":0}")
            echo "fake-agent: ${#marks[@]} bookmarks" >&2
            graph_change "${session:-${FAKE_AGENT_SESSION:-s-fake}}" ""
            ;;
        *'"type":"hello"'*)
            [[ -n ${FAKE_AGENT_V2:-} ]] || continue
            if [[ -n ${FAKE_AGENT_DELTA:-} && $line == *'"graph-delta"'* ]]; then
                delta_on=1
                seqf=",\"seq\":$graph_seq"
                printf '{"type":"hello","v":2,"features":["graph","select","bookmark","promote","graph-delta"]}\n'
            else
                printf '{"type":"hello","v":2,"features":["graph","select","bookmark","promote"]}\n'
            fi
            ;;
        *'"type":"open"'*)
            [[ -n ${FAKE_AGENT_OPEN_DELAY:-} ]] && sleep "$FAKE_AGENT_OPEN_DELAY"
            if [[ $line == *'"connector":"'* ]]; then
                opened_new=1
                printf '{"type":"opened","id":%s,"session":"s-new"}\n' "$id"
                [[ -n $delta_on ]] && graph_line s-new
            else
                printf '{"type":"opened","id":%s,"session":"%s"}\n' "$id" "${FAKE_AGENT_SESSION:-s-fake}"
                [[ -n $delta_on ]] && graph_line "${FAKE_AGENT_SESSION:-s-fake}"
            fi
            ;;
        *'"type":"attach"'*)
            if [[ -n ${FAKE_AGENT_REFUSE_ATTACH:-} ]]; then
                printf '{"type":"error","id":%s,"message":"no session: %s"%s}\n' "$id" "$session" "$tag"
            else
                printf '{"type":"done","id":%s,"usage":{"prompt":0,"completion":0}%s}\n' "$id" "$tag"
                if [[ -n ${FAKE_AGENT_V2:-} && $session == s-other ]]; then
                    stored_for s-other
                    printf '{"type":"graph","nodes":[{"id":0,"role":"Assistant","lines":["fixture of s-other"]}],"conversations":[%s],"session":"s-other","conv":"c-s-other"%s}\n' "$stored" "$seqf"
                elif [[ -n $delta_on ]]; then
                    graph_line "$session"
                fi
            fi
            ;;
        *'"type":"sessions"'*)
            usage='"usage":{"prompt":0,"completion":0}'
            more=""
            [[ -n $opened_new ]] && more=",{\"id\":\"s-new\",\"connector\":\"fake\",\"title\":\"new\",\"state\":\"idle\",$usage}"
            printf '{"type":"sessions","id":%s,"items":[{"id":"%s","connector":"fake","title":"first","state":"idle",%s},{"id":"s-other","connector":"fake","title":"other","state":"busy",%s}%s]}\n' \
                "$id" "${FAKE_AGENT_SESSION:-s-fake}" "$usage" "$usage" "$more"
            ;;
        *'"type":"connectors"'*)
            printf '{"type":"connectors","id":%s,"items":[{"id":"anthropic","mode":"claude-code","fp":null,"available":false,"usage":{"prompt":0,"completion":0}},{"id":"fake","mode":"api-key","fp":"ab12cd","available":true,"usage":{"prompt":12,"completion":34}}]}\n' "$id"
            ;;
        *'"type":"connect"'*)
            connector=""
            [[ $line =~ \"connector\":\"([^\"]*)\" ]] && connector="${BASH_REMATCH[1]}"
            printf '{"type":"done","id":%s,"usage":{"prompt":0,"completion":0}%s}\n' "$id" "$tag"
            ;;
        *'"type":"cancel"'*)
            echo "fake-agent: cancel $id" >&2
            ;;
    esac
done
echo "fake-agent: stdin closed, exiting" >&2
