using System.IO;
using System.Security.Cryptography;
using System.Text.Json;

namespace ReelBridgeSetup;

// A null revision means the user has not read the active shares. Such paths are additions only.
internal sealed record LocalDraft(string[] Paths, string? Password, string? BaseRevision, bool PreviewOnly = false);

internal sealed class DraftStore
{
    private static readonly byte[] Entropy = "ReelBridgeTV.Setup.LocalDraft.v1"u8.ToArray();
    private const int MaxBytes = 1024 * 1024;
    private readonly string _directory;
    private readonly string _path;

    internal DraftStore(string? directory = null)
    {
        directory ??= Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "ReelBridgeTV", "Setup");
        if (!Path.IsPathFullyQualified(directory)) throw new IOException("无法确定本机草稿目录。");
        _directory = Path.GetFullPath(directory);
        _path = Path.Combine(_directory, "draft.dat");
    }

    internal bool Exists => File.Exists(_path);

    private static void Validate(LocalDraft draft)
    {
        if (draft.Paths is null || draft.Paths.Length > 4096 ||
            draft.Password?.Length > 128 || draft.BaseRevision?.Length > 128)
            throw new InvalidDataException("本机草稿格式或长度无效。");
        int length = 0;
        foreach (string path in draft.Paths)
        {
            if (string.IsNullOrWhiteSpace(path) || path.Length > 32767 || !Path.IsPathFullyQualified(path) ||
                !char.IsAsciiLetter(path[0]) || path[1] != ':' || path.Any(char.IsControl))
                throw new InvalidDataException("本机草稿包含无效的目录。");
            length += path.Length;
            if (length > MaxBytes) throw new InvalidDataException("本机草稿过大。");
        }
    }

    private void CheckLocation()
    {
        // A draft created before elevation is still user-controlled in an administrator window.
        for (DirectoryInfo? dir = new(_directory); dir != null; dir = dir.Parent)
            if (dir.Exists && dir.Attributes.HasFlag(FileAttributes.ReparsePoint))
                throw new IOException("本机草稿目录包含目录链接。");
        if (Exists && File.GetAttributes(_path).HasFlag(FileAttributes.ReparsePoint))
            throw new IOException("本机草稿文件不能是链接。");
    }

    internal void Save(LocalDraft draft)
    {
        Validate(draft);
        CheckLocation();
        byte[] clear = JsonSerializer.SerializeToUtf8Bytes(draft);
        byte[] encrypted;
        try
        {
            encrypted = ProtectedData.Protect(clear, Entropy, DataProtectionScope.CurrentUser);
        }
        finally { CryptographicOperations.ZeroMemory(clear); }
        if (encrypted.Length > MaxBytes) throw new InvalidDataException("本机草稿过大。");

        Directory.CreateDirectory(_directory);
        string temp = Path.Combine(_directory, $"draft-{Guid.NewGuid():N}.tmp");
        bool created = false;
        try
        {
            using (var output = new FileStream(temp, FileMode.CreateNew, FileAccess.Write, FileShare.None))
            {
                created = true;
                output.Write(encrypted);
                output.Flush(flushToDisk: true);
            }
            File.Move(temp, _path, overwrite: true);
            created = false;
        }
        finally { if (created) File.Delete(temp); }
    }

    internal LocalDraft? Load()
    {
        CheckLocation();
        byte[] encrypted;
        try
        {
            using var input = new FileStream(_path, FileMode.Open, FileAccess.Read, FileShare.Read);
            if (input.Length is <= 0 or > MaxBytes) throw new InvalidDataException("本机草稿大小异常。");
            encrypted = new byte[(int)input.Length];
            input.ReadExactly(encrypted);
        }
        catch (FileNotFoundException) { return null; }
        catch (DirectoryNotFoundException) { return null; }

        byte[] clear = ProtectedData.Unprotect(encrypted, Entropy, DataProtectionScope.CurrentUser);
        try
        {
            var draft = JsonSerializer.Deserialize<LocalDraft>(clear) ??
                throw new InvalidDataException("本机草稿格式无效。");
            Validate(draft);
            return draft;
        }
        finally { CryptographicOperations.ZeroMemory(clear); }
    }

    internal void Clear()
    {
        CheckLocation();
        if (Exists) File.Delete(_path);
    }
}
