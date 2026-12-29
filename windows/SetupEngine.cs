using System.Diagnostics;
using System.IO;
using System.Security.Principal;
using System.Text;
using System.Text.Json;

namespace ReelBridgeSetup;

public sealed record Folder(string Name, string Path);
public sealed record HomeNetwork(string Name, string Alias, string Ip, string Id, int Index);
public sealed class Reply
{
    public bool Ok { get; init; }
    public string Error { get; init; } = "";
    public string Rev { get; init; } = "";
    public Folder[]? Folders { get; init; }
    public string[] Ips { get; init; } = [];
    public string Network { get; init; } = "";
    public HomeNetwork? Home { get; init; }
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

    internal static string CurrentSid()
    {
        using var user = WindowsIdentity.GetCurrent();
        return user.User!.Value;
    }

    // Paths and passwords stay in the current user's protected draft, never in process arguments.
    internal static void OpenAsAdmin(bool diagnose, bool apply)
    {
        using var child = Process.Start(new ProcessStartInfo(Environment.ProcessPath!)
        {
            UseShellExecute = true, Verb = "runas",
            Arguments = (diagnose ? "--check " : apply ? "--apply " : "--review ") + CurrentSid(),
            WorkingDirectory = Environment.SystemDirectory
        }) ?? throw new InvalidOperationException();
    }

    internal static (bool Diagnose, bool SameUser, bool Apply) ReadLaunch(string[] args)
    {
        if (args is not [_, "--review" or "--check" or "--apply", _]) return (false, true, false);
        bool same = CurrentSid() == args[2];
        return (args[1] == "--check", same, same && args[1] == "--apply");
    }

    // No external .ps1 file, untrusted path interpolation, command-line password or profile.
    private const string Run = """
        $ErrorActionPreference='Stop'
        [Console]::OutputEncoding=[Text.UTF8Encoding]::new($false)
        $code=[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String([Console]::ReadLine()))
        $req=[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String([Console]::ReadLine())) | ConvertFrom-Json
        & ([ScriptBlock]::Create($code)) -Request $req
        """;

    internal static async Task<Reply> Execute(string op, string rev, string[] paths, string? password = null,
        HomeNetwork? home = null)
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
            JsonSerializer.SerializeToUtf8Bytes(new { op, rev, paths, password, home })));
        child.StandardInput.Close();
        await child.WaitForExitAsync();
        await stderr; // Do not log raw PowerShell diagnostics or copy them into the UI.
        if (child.ExitCode != 0) throw new InvalidOperationException();
        return JsonSerializer.Deserialize<Reply>(await stdout, new JsonSerializerOptions(JsonSerializerDefaults.Web))
            ?? throw new InvalidOperationException();
    }
}
