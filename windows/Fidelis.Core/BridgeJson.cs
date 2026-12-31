using System.Text.Json;
using System.Text.Json.Serialization;

namespace Fidelis.Core;

/// <summary>How bridge messages are read: camelCase names, enums by name, and no field the models don't know.</summary>
public static class BridgeJson
{
    public static readonly JsonSerializerOptions Options = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        UnmappedMemberHandling = JsonUnmappedMemberHandling.Disallow,
        Converters = { new JsonStringEnumConverter() },
    };

    public static T Read<T>(JsonElement e) => e.Deserialize<T>(Options) ?? throw new JsonException($"{typeof(T).Name}: null");

    /// <summary>For states that may be absent (no search running): JSON null reads as null.</summary>
    public static T? ReadOrNull<T>(JsonElement e) where T : class => e.ValueKind == JsonValueKind.Null ? null : Read<T>(e);
}
