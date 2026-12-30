using System.IO.Pipes;
using System.Text;
using System.Text.Json;
using Fidelis.Core;
using Xunit;

namespace Fidelis.Core.Tests;

/// <summary>The client against a scripted core on real OS pipes (as the core's standard input and output are).</summary>
public class CoreClientTests
{
    private sealed class FakeCore : IAsyncDisposable
    {
        private readonly AnonymousPipeServerStream toUi = new(PipeDirection.Out);
        private readonly AnonymousPipeServerStream fromUi = new(PipeDirection.In);
        public readonly CoreClient Client;
        private readonly StreamReader requests;
        private readonly StreamWriter replies;
        public FakeCore()
        {
            Client = new CoreClient(new AnonymousPipeClientStream(PipeDirection.In, toUi.ClientSafePipeHandle), new AnonymousPipeClientStream(PipeDirection.Out, fromUi.ClientSafePipeHandle));
            requests = new StreamReader(fromUi, Encoding.UTF8);
            replies = new StreamWriter(toUi, new UTF8Encoding(false)) { AutoFlush = true };
        }
        public async Task<JsonElement> NextRequest() => JsonDocument.Parse((await requests.ReadLineAsync())!).RootElement.Clone();
        public Task Send(string line) => replies.WriteLineAsync(line);
        public void Die() { toUi.Dispose(); }
        public async ValueTask DisposeAsync() { toUi.Dispose(); await Client.DisposeAsync(); fromUi.Dispose(); }
    }

    [Fact]
    public async Task A_call_gets_its_own_result_even_when_answers_arrive_out_of_order()
    {
        await using var core = new FakeCore();
        var a = core.Client.CallAsync("player.toggle");
        var b = core.Client.CallAsync("bridge.ping");
        var ra = await core.NextRequest(); var rb = await core.NextRequest();
        Assert.Equal("player.toggle", ra.GetProperty("method").GetString());
        await core.Send($$"""{"id":{{rb.GetProperty("id").GetInt64()}},"result":"pong"}""");
        await core.Send($$"""{"id":{{ra.GetProperty("id").GetInt64()}},"result":null}""");
        Assert.Equal("pong", (await b).GetString());
        Assert.Equal(JsonValueKind.Null, (await a).ValueKind);
    }

    [Fact]
    public async Task A_core_error_becomes_an_exception_with_its_message()
    {
        await using var core = new FakeCore();
        var call = core.Client.CallAsync("player.next");
        var r = await core.NextRequest();
        await core.Send($$"""{"id":{{r.GetProperty("id").GetInt64()}},"error":"the audio engine is not available"}""");
        var e = await Assert.ThrowsAsync<CoreCallException>(() => call);
        Assert.Equal("the audio engine is not available", e.CoreMessage);
    }

    [Fact]
    public async Task Subscriptions_deliver_typed_states_and_unasked_messages_are_raised()
    {
        await using var core = new FakeCore();
        var got = new TaskCompletionSource<Position>();
        var url = new TaskCompletionSource<string>();
        core.Client.Unasked += (t, s) => { if (t == "openUrl") url.TrySetResult(s.GetString()!); };
        await core.Client.SubscribeAsync<Position>(Topics.Position, p => got.TrySetResult(p));
        Assert.Equal("position", (await core.NextRequest()).GetProperty("subscribe").GetString());
        await core.Send("""{"topic":"position","state":{"positionMs":61000,"durationMs":200002,"index":1}}""");
        await core.Send("""{"topic":"openUrl","state":"https://accounts.spotify.com/authorize"}""");
        Assert.Equal(61_000, (await got.Task.WaitAsync(TimeSpan.FromSeconds(5))).PositionMs);
        Assert.StartsWith("https://accounts.spotify.com", await url.Task.WaitAsync(TimeSpan.FromSeconds(5)));
    }

    [Fact]
    public async Task When_the_core_dies_pending_calls_fail_and_closed_is_raised()
    {
        await using var core = new FakeCore();
        var closed = new TaskCompletionSource();
        core.Client.Closed += () => closed.TrySetResult();
        var call = core.Client.CallAsync("library.play", new { keys = new[] { "path:x" } });
        await core.NextRequest();
        core.Die();
        await closed.Task.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal("the Fidelis engine stopped", (await Assert.ThrowsAsync<CoreCallException>(() => call)).CoreMessage);
    }
}
