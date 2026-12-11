using Microsoft.Data.Sqlite;

static object? Scalar(SqliteConnection connection, string sql)
{
    using var command = connection.CreateCommand();
    command.CommandText = sql;
    return command.ExecuteScalar();
}

static void Execute(SqliteConnection connection, string sql)
{
    using var command = connection.CreateCommand();
    command.CommandText = sql;
    command.ExecuteNonQuery();
}

static void Assert(bool condition, string message)
{
    if (!condition) throw new InvalidOperationException(message);
}

static void ExpectSqliteFailure(SqliteConnection connection, string sql, string label)
{
    try
    {
        Execute(connection, sql);
    }
    catch (SqliteException)
    {
        Console.WriteLine($"PASS: {label} rejected");
        return;
    }
    throw new InvalidOperationException($"{label} unexpectedly succeeded");
}

static async Task WriteWorkerAsync(string connectionString, int worker)
{
    await using var connection = new SqliteConnection(connectionString);
    await connection.OpenAsync();
    Execute(connection, "PRAGMA recursive_triggers=ON");
    Assert(Convert.ToInt64(Scalar(connection, "PRAGMA recursive_triggers")) == 1,
        $"worker {worker} recursive_triggers readback failed");
    Execute(connection, "PRAGMA busy_timeout=10000");

    for (var i = 0; i < 20; i++)
    {
        await using var command = connection.CreateCommand();
        command.CommandText = """
            INSERT INTO events (
              event_id,event_type,schema_version,occurred_at,recorded_at,
              source_kind,source_id,correlation_id,action_id,payload
            ) VALUES ($eventId,'ConcurrentProbe',1,'t','t','system',$source,$correlation,$actionId,$payload)
            """;
        command.Parameters.AddWithValue("$eventId", $"concurrent-{worker}-{i}");
        command.Parameters.AddWithValue("$source", $"worker-{worker}");
        command.Parameters.AddWithValue("$correlation", $"corr-worker-{worker}");
        command.Parameters.AddWithValue("$actionId", $"action-worker-{worker}");
        command.Parameters.AddWithValue("$payload", """{"worker":1}""");
        await command.ExecuteNonQueryAsync();
    }
}

var dbPath = Path.Combine(Path.GetTempPath(), $"pokke-dotnet-sqlite-{Guid.NewGuid():N}.db");
var connectionString = new SqliteConnectionStringBuilder
{
    DataSource = dbPath,
    Pooling = false,
    DefaultTimeout = 30
}.ToString();

try
{
    string sqliteVersion;
    using (var first = new SqliteConnection(connectionString))
    {
        first.Open();
        Execute(first, "PRAGMA recursive_triggers=ON");
        Assert(Convert.ToInt64(Scalar(first, "PRAGMA recursive_triggers")) == 1,
            "first connection recursive_triggers readback failed");

        sqliteVersion = Convert.ToString(Scalar(first, "SELECT sqlite_version()"))!;
        Assert(Convert.ToInt64(Scalar(first, "SELECT json_valid('{}')")) == 1,
            "JSON object validity check failed");
        Assert(Convert.ToString(Scalar(first, "SELECT json_type('{}')")) == "object",
            "JSON top-level object check failed");

        Execute(first, """
        CREATE TABLE events (
            event_sequence INTEGER PRIMARY KEY,
            event_id TEXT NOT NULL UNIQUE CHECK (length(trim(event_id, char(9,10,11,12,13,32))) > 0),
            event_type TEXT NOT NULL CHECK (length(trim(event_type, char(9,10,11,12,13,32))) > 0),
            schema_version INTEGER NOT NULL CHECK (schema_version >= 1),
            occurred_at TEXT NOT NULL,
            recorded_at TEXT NOT NULL,
            source_kind TEXT NOT NULL CHECK (source_kind IN ('human','agent','system')),
            source_id TEXT NOT NULL CHECK (length(trim(source_id, char(9,10,11,12,13,32))) > 0),
            correlation_id TEXT NOT NULL CHECK (length(trim(correlation_id, char(9,10,11,12,13,32))) > 0),
            causation_event_id TEXT CHECK (causation_event_id IS NULL OR length(trim(causation_event_id, char(9,10,11,12,13,32))) > 0),
            message_id TEXT CHECK (message_id IS NULL OR length(trim(message_id, char(9,10,11,12,13,32))) > 0),
            action_id TEXT CHECK (action_id IS NULL OR length(trim(action_id, char(9,10,11,12,13,32))) > 0),
            payload TEXT NOT NULL CHECK (json_valid(payload) AND json_type(payload) = 'object')
        );
        CREATE INDEX idx_events_message ON events(message_id) WHERE message_id IS NOT NULL;
        CREATE INDEX idx_events_action ON events(action_id) WHERE action_id IS NOT NULL;
        CREATE INDEX idx_events_correlation ON events(correlation_id);
        CREATE INDEX idx_events_type ON events(event_type);
        CREATE TRIGGER events_no_update BEFORE UPDATE ON events
        BEGIN SELECT RAISE(ABORT, 'append only'); END;
        CREATE TRIGGER events_no_delete BEFORE DELETE ON events
        BEGIN SELECT RAISE(ABORT, 'append only'); END;
        """);

        using var insert = first.CreateCommand();
        insert.CommandText = """
            INSERT INTO events (
              event_id,event_type,schema_version,occurred_at,recorded_at,
              source_kind,source_id,correlation_id,action_id,payload
            ) VALUES ($eventId,$eventType,1,$occurred,$recorded,'system','coordinator','corr-1','action-1','{}')
            """;
        insert.Parameters.AddWithValue("$eventId", "evt-1");
        insert.Parameters.AddWithValue("$eventType", "ActionDispatchRequested");
        insert.Parameters.AddWithValue("$occurred", "2026-12-11T15:00:00Z");
        insert.Parameters.AddWithValue("$recorded", "2026-12-11T15:00:00Z");
        insert.ExecuteNonQuery();
    }

    using (var second = new SqliteConnection(connectionString))
    {
        second.Open();
        var defaultRecursive = Convert.ToInt64(Scalar(second, "PRAGMA recursive_triggers"));
        Execute(second, "PRAGMA recursive_triggers=ON");
        var configuredRecursive = Convert.ToInt64(Scalar(second, "PRAGMA recursive_triggers"));
        Assert(configuredRecursive == 1, "second connection recursive_triggers readback failed");

        ExpectSqliteFailure(second, "UPDATE events SET event_type='Changed' WHERE event_id='evt-1'", "UPDATE");
        ExpectSqliteFailure(second, "DELETE FROM events WHERE event_id='evt-1'", "DELETE");
        ExpectSqliteFailure(second, """
            INSERT OR REPLACE INTO events (
              event_id,event_type,schema_version,occurred_at,recorded_at,
              source_kind,source_id,correlation_id,action_id,payload
            ) VALUES ('evt-1','Replaced',1,'t','t','system','test','corr-1','action-1','{}')
            """, "INSERT OR REPLACE");
        ExpectSqliteFailure(second, """
            INSERT INTO events (
              event_id,event_type,schema_version,occurred_at,recorded_at,
              source_kind,source_id,correlation_id,action_id,payload
            ) VALUES ('evt-1','Duplicate',1,'t','t','system','test','corr-1','action-1','{}')
            """, "duplicate INSERT");
        ExpectSqliteFailure(second, """
            INSERT INTO events (
              event_id,event_type,schema_version,occurred_at,recorded_at,
              source_kind,source_id,correlation_id,payload
            ) VALUES ('evt-invalid','Invalid',1,'t','t','system','test','corr-1','[]')
            """, "non-object JSON payload");

        var retained = Convert.ToString(Scalar(second, "SELECT event_type FROM events WHERE event_id='evt-1'"));
        Assert(retained == "ActionDispatchRequested", "original event row was not preserved");
        var sequence = Convert.ToInt64(Scalar(second, "SELECT event_sequence FROM events WHERE event_id='evt-1'"));
        Assert(sequence == 1, "EventSequence was not generated as expected");

        Console.WriteLine($"Microsoft.Data.Sqlite assembly: {typeof(SqliteConnection).Assembly.GetName().Version}");
        Console.WriteLine($".NET runtime: {Environment.Version}");
        Console.WriteLine($"Native SQLite: {sqliteVersion}");
        Console.WriteLine($"Connection 2 recursive_triggers before configuration: {defaultRecursive}");
        Console.WriteLine($"Connection 2 recursive_triggers after configuration/readback: {configuredRecursive}");
        Console.WriteLine("PASS: DDL v2, JSON1, append-only triggers, REPLACE protection, duplicate rejection, payload object check, original row retention");
    }

    // Concurrent writer probe: 8 independent connections, 20 events each.
    var workers = Enumerable.Range(0, 8)
        .Select(worker => WriteWorkerAsync(connectionString, worker));
    await Task.WhenAll(workers);

    using (var verify = new SqliteConnection(connectionString))
    {
        verify.Open();
        Execute(verify, "PRAGMA recursive_triggers=ON");
        var total = Convert.ToInt64(Scalar(verify, "SELECT COUNT(*) FROM events"));
        var distinctIds = Convert.ToInt64(Scalar(verify, "SELECT COUNT(DISTINCT event_id) FROM events"));
        var minSequence = Convert.ToInt64(Scalar(verify, "SELECT MIN(event_sequence) FROM events"));
        var maxSequence = Convert.ToInt64(Scalar(verify, "SELECT MAX(event_sequence) FROM events"));
        var actionGroups = Convert.ToInt64(Scalar(verify, "SELECT COUNT(DISTINCT action_id) FROM events WHERE event_type='ConcurrentProbe'"));
        Assert(total == 161, $"expected 161 events, got {total}");
        Assert(distinctIds == 161, $"expected 161 distinct EventIds, got {distinctIds}");
        Assert(minSequence == 1 && maxSequence == 161, $"unexpected sequence range {minSequence}..{maxSequence}");
        Assert(actionGroups == 8, $"expected 8 distinct ActionIds, got {actionGroups}");
        Console.WriteLine("PASS: 8 concurrent connections x 20 inserts; 160 concurrent events, no lost/duplicate IDs, contiguous EventSequence");
    }
}
finally
{
    SqliteConnection.ClearAllPools();
    if (File.Exists(dbPath)) File.Delete(dbPath);
}
