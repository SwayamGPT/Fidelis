using System.Collections.Concurrent;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Fidelis.Core;

/// <summary>An error the core answered with (e.g. "the audio engine is not available").</summary>
public sealed class CoreCallException(string method, string message) : Exception($"{method}: {message}")
{
    public string Method { get; } = method;
    public string CoreMessage { get; } = message;
}

/// <summary>
/// The front end's side of the bridge (app/desktop-core/.../bridge/UiBridge.kt): one JSON message per line.
/// Calls return their result (or throw <see cref="CoreCallException"/>); subscriptions deliver each topic's state,
/// typed, at once and on every change. Callbacks run on the reader thread: a UI marshals them itself.
/// </summary>
public sealed class CoreClient : IAsyncDisposable
{
    private readonly StreamReader reader;
    private readonly Stream toCore;
    private readonly SemaphoreSlim writeLock = new(1, 1);
    private readonly ConcurrentDictionary<long, TaskCompletionSource<JsonElement>> pending = new();
    private readonly ConcurrentDictionary<string, Action<JsonElement>> topics = new();
    private readonly Task readLoop;
    private long nextId;

    /// <summary>A message the core sent unasked, e.g. ("openUrl", "https://...").</summary>
    public event Action<string, JsonElement>? Unasked;
    /// <summary>A state the models could not read (the contract test should have caught it).</summary>
    public event Action<string, Exception>? BadState;
    /// <summary>The core's end closed (it exited or crashed); every pending call has failed.</summary>
    public event Action? Closed;

    public CoreClient(Stream fromCore, Stream toCore)
    {
        reader = new StreamReader(fromCore, new UTF8Encoding(false));
        this.toCore = toCore;
        readLoop = Task.Run(ReadAsync);
    }

    public async Task<JsonElement> CallAsync(string method, object? parameters = null, CancellationToken ct = default)
    {
        var id = Interlocked.Increment(ref nextId);
        var tcs = new TaskCompletionSource<JsonElement>(TaskCreationOptions.RunContinuationsAsynchronously);
        pending[id] = tcs;
        var msg = new JsonObject { ["id"] = id, ["method"] = method, ["params"] = parameters is null ? new JsonObject() : JsonSerializer.SerializeToNode(parameters, BridgeJson.Options) };
        await WriteAsync(msg, ct);
        using (ct.Register(() => tcs.TrySetCanceled(ct)))
        {
            var r = await tcs.Task.ConfigureAwait(false);
            if (r.TryGetProperty("error", out var err) && err.ValueKind == JsonValueKind.String) throw new CoreCallException(method, err.GetString()!);
            return r.TryGetProperty("result", out var res) ? res : default;
        }
    }

    public async Task<T> CallAsync<T>(string method, object? parameters = null, CancellationToken ct = default) =>
        BridgeJson.Read<T>(await CallAsync(method, parameters, ct));

    /// <summary>Follows [topic]; [onState] gets its state now and on every change.</summary>
    public Task SubscribeAsync<T>(string topic, Action<T> onState, CancellationToken ct = default)
    {
        topics[topic] = e =>
        {
            T value;
            try { value = BridgeJson.Read<T>(e); }
            catch (Exception ex) { BadState?.Invoke(topic, ex); return; }
            onState(value);
        };
        return WriteAsync(new JsonObject { ["subscribe"] = topic }, ct);
    }

    /// <summary>A topic whose state may be null (the search topic when nothing is searched).</summary>
    public Task SubscribeNullableAsync<T>(string topic, Action<T?> onState, CancellationToken ct = default) where T : class
    {
        topics[topic] = e =>
        {
            T? value;
            try { value = BridgeJson.ReadOrNull<T>(e); }
            catch (Exception ex) { BadState?.Invoke(topic, ex); return; }
            onState(value);
        };
        return WriteAsync(new JsonObject { ["subscribe"] = topic }, ct);
    }

    private async Task WriteAsync(JsonNode msg, CancellationToken ct)
    {
        var bytes = Encoding.UTF8.GetBytes(msg.ToJsonString() + "\n");
        await writeLock.WaitAsync(ct).ConfigureAwait(false);
        try { await toCore.WriteAsync(bytes, ct).ConfigureAwait(false); await toCore.FlushAsync(ct).ConfigureAwait(false); }
        finally { writeLock.Release(); }
    }

    private async Task ReadAsync()
    {
        try
        {
            while (await reader.ReadLineAsync().ConfigureAwait(false) is { } line)
            {
                if (line.Length == 0) continue;
                JsonElement msg;
                try { msg = JsonDocument.Parse(line).RootElement.Clone(); } catch (JsonException) { continue; }
                if (msg.TryGetProperty("id", out var id) && id.ValueKind == JsonValueKind.Number)
                {
                    if (pending.TryRemove(id.GetInt64(), out var tcs)) tcs.TrySetResult(msg);
                }
                else if (msg.TryGetProperty("topic", out var t) && t.GetString() is { } topic)
                {
                    if (msg.TryGetProperty("error", out var err)) { BadState?.Invoke(topic, new CoreCallException("subscribe " + topic, err.GetString() ?? "")); continue; }
                    var state = msg.TryGetProperty("state", out var s) ? s : default;
                    if (topics.TryGetValue(topic, out var handler)) handler(state); else Unasked?.Invoke(topic, state);
                }
            }
        }
        catch (Exception) { /* the core's end failed: treated as closed below */ }
        foreach (var p in pending.Values) p.TrySetException(new CoreCallException("bridge", "the Fidelis engine stopped"));
        pending.Clear();
        Closed?.Invoke();
    }

    public async ValueTask DisposeAsync()
    {
        await toCore.DisposeAsync(); // the core sees end of input and shuts down
        await Task.WhenAny(readLoop, Task.Delay(3000));
        reader.Dispose();
    }
}
