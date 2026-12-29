using System.Diagnostics;
using System.IO;
using System.Security.Cryptography;

namespace ReelBridgeSetup;

internal static class SetupInput
{
    internal static string? PasswordError(string value)
    {
        if (value.Length == 0) return null;
        if (value.Length is < 4 or > 128) return "连接密码需要 4–128 个字符。";
        if (value.Any(char.IsControl) || value.Trim().Length != value.Length)
            return "密码请勿使用控制字符或首尾空格。";
        return null;
    }

    internal static string GeneratePassword()
    {
        const string chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
        string value;
        do
        {
            value = new string(RandomNumberGenerator.GetItems<char>(chars.AsSpan(), 16));
        } while (!(value.Any(char.IsAsciiLetterUpper) && value.Any(char.IsAsciiLetterLower)
                   && value.Any(char.IsAsciiDigit)));
        return value;
    }

    internal static bool LocalPath(string path) =>
        path.Length >= 4 && char.IsAsciiLetter(path[0]) && path[1] == ':' && path[2] == '\\' &&
        !path.Any(char.IsControl) && !path.AsSpan(2).Contains(':') && !path.Contains('"') &&
        Path.IsPathFullyQualified(path);

    internal static ProcessStartInfo Explorer(string path)
    {
        if (!LocalPath(path) || !Directory.Exists(path)) throw new DirectoryNotFoundException();
        var folder = Path.GetFullPath(path);
        if (!LocalPath(folder) || new DriveInfo(folder[..3]).DriveType is not (DriveType.Fixed or DriveType.Removable))
            throw new DirectoryNotFoundException();
        return new ProcessStartInfo(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Windows), "explorer.exe"))
        {
            UseShellExecute = false,
            ArgumentList = { folder },
            WorkingDirectory = Environment.SystemDirectory
        };
    }
}
