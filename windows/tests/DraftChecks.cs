using System.IO;
using System.Security.Cryptography;
using System.Text;

namespace ReelBridgeSetup;

internal static class DraftChecks
{
    private static void Check(bool ok, string reason)
    {
        if (!ok) throw new Exception(reason);
    }

    internal static void Run()
    {
        var root = Directory.CreateTempSubdirectory("ReelBridgeTV-Draft-");
        var store = new DraftStore(root.FullName);
        var neighbor = Path.Combine(root.FullName, "unrelated.txt");
        var file = Path.Combine(root.FullName, "draft.dat");
        try
        {
            Check(!store.Exists && store.Load() == null, "Unexpected initial draft");
            File.WriteAllText(neighbor, "untouched");
            var first = new LocalDraft([@"D:\影片\private-folder", @"E:\音乐"], "Test-" + Guid.NewGuid().ToString("N"), null);
            store.Save(first);
            Check(store.Exists, "Draft missing after save");
            var bytes = File.ReadAllBytes(file);
            Check(bytes.AsSpan().IndexOf(Encoding.UTF8.GetBytes(first.Password!)) < 0 &&
                  bytes.AsSpan().IndexOf("private-folder"u8) < 0, "Draft contains clear text");
            var loaded = new DraftStore(root.FullName).Load();
            Check(loaded != null && loaded.Paths.SequenceEqual(first.Paths) &&
                  loaded.Password == first.Password && loaded.BaseRevision == null, "Draft did not survive restart");

            var second = new LocalDraft([], first.Password, "");
            store.Save(second);
            Check(store.Load() is { Paths.Length: 0, BaseRevision: "" } restored &&
                  restored.Password == second.Password, "Password-only draft did not round-trip");
            try
            {
                store.Save(new LocalDraft([@"\\host\share"], null, ""));
                throw new Exception("Accepted a network path");
            }
            catch (InvalidDataException) { }
            Check(store.Load()?.Password == first.Password, "Invalid save replaced previous draft");
            store.Save(new LocalDraft([@"D:\Music"], null, "saved-revision"));
            Check(store.Load() is { Password: null, BaseRevision: "saved-revision" }, "Revision or automatic mode lost");
            Check(root.GetFiles("*.tmp").Length == 0, "Temporary draft left behind");

            bytes[^1] ^= 1;
            File.WriteAllBytes(file, bytes);
            try
            {
                store.Load();
                throw new Exception("Corrupted draft accepted");
            }
            catch (CryptographicException) { }
            using (var oversized = File.OpenWrite(file)) oversized.SetLength(2 * 1024 * 1024);
            try
            {
                store.Load();
                throw new Exception("Oversized draft accepted");
            }
            catch (InvalidDataException) { }
            store.Clear();
            store.Clear();
            Check(!store.Exists && store.Load() == null, "Draft not cleared");
            Check(File.ReadAllText(neighbor) == "untouched", "Neighboring file was changed");
            Console.WriteLine("OK: private draft, restart, replacement, validation, corruption and cleanup");
        }
        finally
        {
            File.Delete(file);
            File.Delete(neighbor);
            root.Delete();
        }
    }
}
