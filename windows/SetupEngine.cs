using System.Diagnostics;
using System.IO;
using System.Security.Principal;
using System.Text;
using System.Text.Json;

namespace ReelBridgeSetup;

public sealed record Folder(string Name, string Path);
public sealed class Reply
{
    public bool Ok { get; init; }
    public string Error { get; init; } = "";
    public string Rev { get; init; } = "";
    public Folder[]? Folders { get; init; }
    public string[] Ips { get; init; } = [];
    public string[] Issues { get; init; } = [];
    public string Password { get; init; } = "";
}

internal static class SetupEngine
{
    internal static readonly string Home = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "ReelBridgeTV.Share");
    internal static bool IsAdmin()
    {
        using WindowsIdentity user = WindowsIdentity.GetCurrent();
        return new WindowsPrincipal(user).IsInRole(WindowsBuiltInRole.Administrator);
    }

    // Elevation may restore a draft and run read-only diagnostics. Changes require confirmation.
    internal static void OpenAsAdmin(string[] paths, bool diagnose)
    {
        var request = Convert.ToBase64String(JsonSerializer.SerializeToUtf8Bytes(paths));
        if (request.Length > 30000) throw new InvalidOperationException();
        using var child = Process.Start(new ProcessStartInfo(Environment.ProcessPath!)
        {
            UseShellExecute = true, Verb = "runas", Arguments = (diagnose ? "--check " : "--review ") + request,
            WorkingDirectory = Environment.SystemDirectory
        }) ?? throw new InvalidOperationException();
    }

    internal static (bool Diagnose, string[] Paths) ReadLaunch(string[] args)
    {
        if (args is not [_, "--review" or "--check", _]) return (false, []);
        try
        {
            var paths = (JsonSerializer.Deserialize<string[]>(Convert.FromBase64String(args[2])) ?? [])
                .Where(p => !string.IsNullOrWhiteSpace(p) && Path.IsPathFullyQualified(p)
                    && !p.StartsWith('\\') && !p.Any(char.IsControl)).ToArray();
            return (args[1] == "--check", paths);
        }
        catch (Exception e) when (e is FormatException or JsonException) { return (false, []); }
    }

    // No external .ps1 file, untrusted path interpolation, command-line password or profile.
    private const string Run = """
        $ErrorActionPreference='Stop'
        [Console]::OutputEncoding=[Text.UTF8Encoding]::new($false)
        $code=[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String([Console]::ReadLine()))
        $req=[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String([Console]::ReadLine())) | ConvertFrom-Json
        & ([ScriptBlock]::Create($code)) -Request $req
        """;

    internal static async Task<Reply> Execute(string op, string rev, string[] paths)
    {
        var ps = Path.Combine(Environment.SystemDirectory, @"WindowsPowerShell\v1.0");
        using Stream script = typeof(SetupEngine).Assembly.GetManifestResourceStream("Sharing.ps1")!;
        using var bytes = new MemoryStream();
        await script.CopyToAsync(bytes);
        var start = new ProcessStartInfo(Path.Combine(ps,"powershell.exe"))
        {
            UseShellExecute = false,
            RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true,
            StandardInputEncoding = new UTF8Encoding(false),
            StandardOutputEncoding = new UTF8Encoding(false),
            CreateNoWindow = true, WorkingDirectory = Environment.SystemDirectory,
            Arguments = "-NoLogo -NoProfile -NonInteractive -Command \"" + Run + "\""
        };
        start.Environment["PSModulePath"] = Path.Combine(ps, "Modules");
        using var child = Process.Start(start) ?? throw new InvalidOperationException();
        var stdout = child.StandardOutput.ReadToEndAsync();
        var stderr = child.StandardError.ReadToEndAsync();
        await child.StandardInput.WriteLineAsync(Convert.ToBase64String(bytes.ToArray()));
        await child.StandardInput.WriteLineAsync(Convert.ToBase64String(
            JsonSerializer.SerializeToUtf8Bytes(new { op, rev, paths })));
        child.StandardInput.Close();
        await child.WaitForExitAsync();
        await stderr; // Do not log raw PowerShell diagnostics or copy them into the UI.
        if (child.ExitCode != 0) throw new InvalidOperationException();
        return JsonSerializer.Deserialize<Reply>(await stdout, new JsonSerializerOptions(JsonSerializerDefaults.Web))
            ?? throw new InvalidOperationException();
    }
}
