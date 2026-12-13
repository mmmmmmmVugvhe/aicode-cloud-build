"""Execute the DAO's real SQL with sqlite3; does not exercise Room or CursorWindow."""
import json
from pathlib import Path
import re
import sqlite3
import unittest

ROOT = Path(__file__).resolve().parents[1]
LOCAL = ROOT / 'app/src/main/java/com/aicode/feature/agent/data/local'
PROTOCOL_COLUMNS = frozenset({
    'toolCallsJson', 'toolCallId', 'signature', 'thinkingBlocksJson',
})
SESSION = 'paging-session'


def query_sql(source, method):
    declaration = re.search(r'\bfun\s+' + re.escape(method) + r'\s*\(', source)
    if declaration is None:
        raise ValueError(f'DAO method not found: {method}')
    prefix = source[:declaration.start()]
    annotation = prefix[prefix.rfind('@Query('):]
    match = re.fullmatch(
        r'@Query\(\s*(?:"""(?P<raw>.*?)"""|(?P<quoted>"(?:\\.|[^"\\])*"))'
        r'\s*\)\s*(?:suspend\s+)?', annotation, re.DOTALL,
    )
    if match is None:
        raise ValueError(f'Cannot extract literal @Query for {method}')
    return match.group('raw') if match.group('raw') is not None else json.loads(match.group('quoted'))


def message(number, session=SESSION):
    return {
        'id': f'm{number}' if session == SESSION else f'other-{number}',
        'sessionId': session,
        'role': ('USER', 'ASSISTANT', 'TOOL')[number % 3],
        'content': f'显示正文 {number}\n第二行',
        'timestamp': number * 100,
        'toolCallsJson': json.dumps([{'id': f'call-{number}', 'name': 'Bash'}]),
        'toolCallId': f'call-{number}',
        'toolName': f'tool-{number}',
        'toolArgs': json.dumps({'command': f'printf "命令 {number}"'}, ensure_ascii=False),
        'isError': number % 2,
        'reasoning': f'思考过程 {number}',
        'signature': f'opaque-signature-{number}',
        'attachmentsJson': json.dumps([{'name': f'图片{number}.png', 'path': f'/tmp/{number}.png'}], ensure_ascii=False),
        'isCompacted': number % 2,
        'isContextSummary': (number // 2) % 2,
        'isCompactionMarker': (number // 3) % 2,
        'inputTokens': 1000 + number,
        'outputTokens': 2000 + number,
        'thinkingBlocksJson': json.dumps([{'type': 'redacted_thinking', 'data': f'opaque-{number}'}]),
        'cachedInputTokens': 3000 + number,
        'isContextExcluded': (number // 4) % 2,
        'compactedBySummaryId': f'summary-{number}',
    }


class AgentMessagePagingTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.source = (LOCAL / 'dao/AgentMessageDao.kt').read_text(encoding='utf-8')
        database = (LOCAL / 'database/AgentDatabase.kt').read_text(encoding='utf-8')
        version = re.search(r'const val SCHEMA_VERSION\s*=\s*(\d+)', database).group(1)
        schema = ROOT / 'app/schemas/com.aicode.feature.agent.data.local.database.AgentDatabase' / f'{version}.json'
        entities = json.loads(schema.read_text(encoding='utf-8'))['database']['entities']
        cls.table = next(entity for entity in entities if entity['tableName'] == 'agent_messages')
        cls.columns = [field['columnName'] for field in cls.table['fields']]
        cls.large_payload = 'x' * (1024 * 1024 + 1)

    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.addCleanup(self.db.close)
        self.db.row_factory = sqlite3.Row
        self.db.execute(self.table['createSql'].replace('${TABLE_NAME}', 'agent_messages'))
        for index in self.table['indices']:
            self.db.execute(index['createSql'].replace('${TABLE_NAME}', 'agent_messages'))
        self.messages = [message(number) for number in range(1, 9)]
        self.messages[0].update({
            name: None for name in PROTOCOL_COLUMNS | {
                'toolName', 'toolArgs', 'reasoning', 'attachmentsJson', 'compactedBySummaryId',
            }
        })
        self.messages[-1].update({
            'toolCallsJson': json.dumps([{'arguments': self.large_payload}]),
            'toolCallId': 'call-' + self.large_payload,
            'signature': 'signature-' + self.large_payload,
            'thinkingBlocksJson': json.dumps([{'type': 'redacted_thinking', 'data': self.large_payload}]),
        })
        placeholders = ', '.join('?' for _ in self.columns)
        columns = ', '.join(f'`{name}`' for name in self.columns)
        rows = [self.messages[index] for index in (5, 0, 7, 2, 4, 1, 6, 3)]
        rows += [message(0, 'other-session'), message(99, 'other-session')]
        self.db.executemany(
            f'INSERT INTO agent_messages ({columns}) VALUES ({placeholders})',
            [[row[name] for name in self.columns] for row in rows],
        )
        self.db.commit()

    def read(self, method, **parameters):
        return self.db.execute(query_sql(self.source, method), parameters).fetchall()

    def paged(self, limit, session=SESSION):
        return self.read('getMessagesBySessionPaged', sessionId=session, limit=limit)

    def test_paging_does_not_read_large_protocol_columns(self):
        for name in PROTOCOL_COLUMNS:
            self.assertGreater(len(self.messages[-1][name]), 1024 * 1024)
        attempted = []

        def forbid_protocol_reads(action, table, column, database, trigger):
            if action == sqlite3.SQLITE_READ and table == 'agent_messages' and column in PROTOCOL_COLUMNS:
                attempted.append(column)
                return sqlite3.SQLITE_DENY
            return sqlite3.SQLITE_OK

        self.db.set_authorizer(forbid_protocol_reads)
        try:
            rows = self.paged(3)
        finally:
            self.db.set_authorizer(None)
        self.assertEqual(attempted, [])
        self.assertEqual([row['id'] for row in rows], ['m6', 'm7', 'm8'])
        for row in rows:
            for name in PROTOCOL_COLUMNS:
                with self.subTest(message=row['id'], column=name):
                    self.assertIsNone(row[name])

    def test_paging_preserves_every_other_entity_field(self):
        rows = self.paged(20)
        self.assertEqual(len(rows), len(self.messages))
        for row, original in zip(rows, self.messages):
            with self.subTest(message=original['id']):
                self.assertEqual(set(row.keys()), set(self.columns))
                self.assertEqual(len(row.keys()), len(self.columns))
                for name in self.columns:
                    if name in PROTOCOL_COLUMNS:
                        continue
                    with self.subTest(column=name):
                        self.assertEqual(row[name], original[name])

    def test_full_history_and_id_reads_keep_original_protocol_values(self):
        self.paged(3)
        for method in ('getMessagesBySession', 'getMessagesBySessionOnce'):
            with self.subTest(method=method):
                rows = self.read(method, sessionId=SESSION)
                self.assertEqual([dict(row) for row in rows], self.messages)
        for original in self.messages:
            with self.subTest(method='getMessageById', message=original['id']):
                rows = self.read('getMessageById', id=original['id'])
                self.assertEqual([dict(row) for row in rows], [original])
        self.assertEqual(self.read('getMessageById', id='missing'), [])

    def test_initial_page_and_load_more_preserve_latest_first_selection_and_ascending_output(self):
        previous = []
        for limit, expected in (
            (3, ['m6', 'm7', 'm8']),
            (6, ['m3', 'm4', 'm5', 'm6', 'm7', 'm8']),
            (20, ['m1', 'm2', 'm3', 'm4', 'm5', 'm6', 'm7', 'm8']),
        ):
            with self.subTest(limit=limit):
                rows = self.paged(limit)
                ids = [row['id'] for row in rows]
                self.assertEqual(ids, expected)
                self.assertEqual(len(ids), len(set(ids)))
                if previous:
                    self.assertEqual(ids[-len(previous):], previous)
                previous = ids
        self.assertEqual(self.paged(0), [])
        self.assertEqual(self.paged(3, session='missing-session'), [])


if __name__ == '__main__':
    unittest.main()
