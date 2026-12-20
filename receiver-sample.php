<?php
// Muse Link for Amazfit receiver for shared hosting.
// Place this file in the public directory of a (sub)domain as receiver.php,
// and create the data directory OUTSIDE the public directory:
//   ~/muse-link-data/  (writable by PHP)
// Set the secret below to the same string used in the sender URLs:
//   POST /receiver.php?kind=health&key=<SECRET>
//   POST /receiver.php?kind=message&key=<SECRET>
//   GET  /receiver.php?kind=ping
// Alternatively rewrite URLs so /health-<SECRET> and /message-<SECRET>
// reach this script (see .htaccess sample).

declare(strict_types=1);

$SECRET = 'CHANGE_ME';
// Adjust the levels so this points OUTSIDE the public directory.
$DATA_DIR = dirname(__DIR__, 2) . '/muse-link-data';

header('Content-Type: application/json; charset=utf-8');

$kind = $_GET['kind'] ?? '';
$key = $_GET['key'] ?? '';

// Support pretty paths: /health-<secret>, /message-<secret>, /ping
$path = parse_url($_SERVER['REQUEST_URI'] ?? '', PHP_URL_PATH) ?? '';
if (preg_match('#/(health|message)-([^/]+)$#', $path, $m)) {
    $kind = $m[1];
    $key = $m[2];
} elseif (preg_match('#/ping$#', $path)) {
    $kind = 'ping';
}


// Retention: health 30 days, messages last 5. Adjust to taste.
// Enforced by the receiver itself on every POST, so nothing accumulates
// beyond that and the reader does not need to come and delete.
$HEALTH_KEEP_DAYS = 30;
$MESSAGE_KEEP = 5;

// Every read-modify-write of the data files (append, sequence counter,
// trimming, purge) and every read-back runs under one exclusive lock, so two
// requests at once cannot hand out the same seq or drop each other's lines.
function with_data_lock($dataDir, callable $fn) {
    if (!is_dir($dataDir)) {
        mkdir($dataDir, 0700, true);
    }
    $lock = fopen($dataDir . '/.lock', 'c');
    if ($lock === false || !flock($lock, LOCK_EX)) {
        http_response_code(500);
        echo json_encode(['ok' => false, 'error' => 'lock failed']);
        exit;
    }
    try {
        return $fn();
    } finally {
        flock($lock, LOCK_UN);
        fclose($lock);
    }
}

// Reading the whole 30-day file on every POST (every 15-30 minutes) is
// wasteful on shared hosting, and records only age out day by day, so trim
// at most once per UTC day. The day of the last trim is kept in a file.
function trim_health($dataDir, $keepDays) {
    $file = $dataDir . '/health.jsonl';
    if (!is_file($file)) return;
    $marker = $dataDir . '/health-trimmed-on.txt';
    $today = gmdate('Y-m-d');
    if (is_file($marker) && trim((string)file_get_contents($marker)) === $today) {
        return;
    }
    file_put_contents($marker, $today, LOCK_EX);
    $cutoff = time() - $keepDays * 86400;
    $kept = [];
    foreach (file($file, FILE_IGNORE_NEW_LINES | FILE_SKIP_EMPTY_LINES) as $line) {
        $rec = json_decode($line, true);
        $t = strtotime($rec['received_at'] ?? '');
        if ($t !== false && $t >= $cutoff) $kept[] = $line;
    }
    file_put_contents($file, $kept ? implode("\n", $kept) . "\n" : '', LOCK_EX);
}

function next_message_seq($dataDir) {
    $counter = $dataDir . '/message-seq.txt';
    $seq = is_file($counter) ? (int)file_get_contents($counter) : 0;
    if ($seq <= 0) {
        $file = $dataDir . '/messages.jsonl';
        $seq = is_file($file)
            ? count(file($file, FILE_IGNORE_NEW_LINES | FILE_SKIP_EMPTY_LINES))
            : 0;
    }
    $seq++;
    file_put_contents($counter, (string)$seq, LOCK_EX);
    return $seq;
}

function trim_messages($dataDir, $keep) {
    $file = $dataDir . '/messages.jsonl';
    if (!is_file($file)) return;
    $lines = file($file, FILE_IGNORE_NEW_LINES | FILE_SKIP_EMPTY_LINES);
    if (count($lines) > $keep) {
        $lines = array_slice($lines, -$keep);
        file_put_contents($file, implode("\n", $lines) . "\n", LOCK_EX);
    }
}

if ($kind === 'ping') {
    echo json_encode(['ok' => true]);
    exit;
}


// Authenticated maintenance: drop plaintext records, keep encrypted only.
// POST only, so a link preview or an accidental visit cannot delete data:
//   POST /receiver.php?kind=purge-plaintext&key=<SECRET>
if ($kind === 'purge-plaintext') {
    if (!hash_equals($SECRET, (string)$key) || $SECRET === 'CHANGE_ME') {
        http_response_code(404);
        echo json_encode(['ok' => false]);
        exit;
    }
    if (($_SERVER['REQUEST_METHOD'] ?? '') !== 'POST') {
        http_response_code(405);
        echo json_encode(['ok' => false]);
        exit;
    }
    $result = with_data_lock($DATA_DIR, static function () use ($DATA_DIR) {
        $result = [];
        foreach (['health.jsonl', 'messages.jsonl'] as $name) {
            $file = $DATA_DIR . '/' . $name;
            if (!is_file($file)) { $result[$name] = [0, 0]; continue; }
            $lines = file($file, FILE_IGNORE_NEW_LINES | FILE_SKIP_EMPTY_LINES);
            $kept = [];
            foreach ($lines as $line) {
                $rec = json_decode($line, true);
                if (($rec['payload']['enc'] ?? '') === 'aes-256-gcm') {
                    $kept[] = $line;
                }
            }
            file_put_contents($file,
                $kept ? implode("\n", $kept) . "\n" : '', LOCK_EX);
            $result[$name] = [count($lines), count($kept)];
        }
        return $result;
    });
    echo json_encode(['ok' => true, 'result' => $result]);
    exit;
}

// Authenticated read-back for the reader (Muse or any client that can only
// reach the receiver over HTTPS):
//   GET /receiver.php?kind=latest&key=<SECRET>
//   GET /receiver.php?kind=messages&since=<line count>&key=<SECRET>
if (in_array($kind, ['latest', 'messages'], true)) {
    if (!hash_equals($SECRET, (string)$key) || $SECRET === 'CHANGE_ME') {
        http_response_code(404);
        echo json_encode(['ok' => false]);
        exit;
    }
    if ($kind === 'latest') {
        // health-latest.json is replaced atomically by rename(); no lock.
        $latest = $DATA_DIR . '/health-latest.json';
        echo is_file($latest) ? file_get_contents($latest)
            : json_encode(['ok' => false, 'error' => 'no data']);
        exit;
    }
    $since = max(0, (int)($_GET['since'] ?? 0));
    $file = $DATA_DIR . '/messages.jsonl';
    // Under the lock: trim_messages() rewrites the file in place.
    $lines = with_data_lock($DATA_DIR, static function () use ($file) {
        return is_file($file)
            ? file($file, FILE_IGNORE_NEW_LINES | FILE_SKIP_EMPTY_LINES) : [];
    });
    $records = array_map(static fn($l) => json_decode($l, true), $lines);
    // seq is a monotonic total; old records without seq count from 1.
    $total = 0;
    foreach ($records as $i => $rec) {
        $seq = (int)($rec['seq'] ?? ($i + 1));
        $records[$i]['seq'] = $seq;
        if ($seq > $total) $total = $seq;
    }
    $new = array_values(array_filter(
        $records, static fn($r) => $r['seq'] > $since));
    echo json_encode([
        'count' => $total,
        'messages' => $new,
    ], JSON_UNESCAPED_UNICODE);
    exit;
}

if (!in_array($kind, ['health', 'message'], true)
        || !hash_equals($SECRET, (string)$key)
        || $SECRET === 'CHANGE_ME') {
    http_response_code(404);
    echo json_encode(['ok' => false]);
    exit;
}

if (($_SERVER['REQUEST_METHOD'] ?? '') !== 'POST') {
    http_response_code(405);
    echo json_encode(['ok' => false]);
    exit;
}

$body = file_get_contents('php://input');
$payload = json_decode($body ?: '', true);
if (!is_array($payload)) {
    http_response_code(400);
    echo json_encode(['ok' => false, 'error' => 'invalid json']);
    exit;
}

$ok = with_data_lock($DATA_DIR, static function () use (
        $DATA_DIR, $kind, $payload, $HEALTH_KEEP_DAYS, $MESSAGE_KEEP) {
    $record = [
        'received_at' => gmdate('Y-m-d\TH:i:s\Z'),
        'from' => $_SERVER['REMOTE_ADDR'] ?? '',
        'payload' => $payload,
    ];
    if ($kind === 'message') {
        $record['seq'] = next_message_seq($DATA_DIR);
    }
    $line = json_encode($record, JSON_UNESCAPED_UNICODE) . "\n";

    $file = $DATA_DIR . '/'
        . ($kind === 'health' ? 'health.jsonl' : 'messages.jsonl');
    if (file_put_contents($file, $line, FILE_APPEND | LOCK_EX) === false) {
        return false;
    }

    if ($kind === 'health') {
        trim_health($DATA_DIR, $HEALTH_KEEP_DAYS);
        $latest = $DATA_DIR . '/health-latest.json';
        $tmp = $latest . '.tmp';
        file_put_contents($tmp,
            json_encode($record, JSON_UNESCAPED_UNICODE), LOCK_EX);
        rename($tmp, $latest);
    } else {
        trim_messages($DATA_DIR, $MESSAGE_KEEP);
    }
    return true;
});
if (!$ok) {
    http_response_code(500);
    echo json_encode(['ok' => false, 'error' => 'write failed']);
    exit;
}
echo json_encode(['ok' => true]);
