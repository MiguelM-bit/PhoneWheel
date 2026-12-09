using System;
using System.IO;

namespace PhoneWheel.Server.UI.Maintenance;

/// <summary>
/// Remove arquivos de cache gerados pelo aplicativo (inclui o perfil do WebView2
/// criado por versões anteriores, quando o teste de controle ainda era embutido).
/// </summary>
public static class CacheCleaner
{
    private const string LegacyWebView2Folder = "PhoneWheel.Server.UI.exe.WebView2";
    private const string CrashLogFileName = "crash.log";

    /// <summary>Tamanho máximo do crash.log antes de ser reiniciado.</summary>
    public const long MaxCrashLogBytes = 5 * 1024 * 1024;

    /// <summary>
    /// Apaga o cache e devolve o total de bytes liberados.
    /// </summary>
    public static long Clean()
    {
        var baseDir = AppDomain.CurrentDomain.BaseDirectory;
        long freed = 0;

        var webView2Dir = Path.Combine(baseDir, LegacyWebView2Folder);
        if (Directory.Exists(webView2Dir))
        {
            freed += DirectorySize(webView2Dir);
            TryDeleteDirectory(webView2Dir);
        }

        freed += TrimCrashLog();

        foreach (var tmp in Directory.EnumerateFiles(baseDir, "*.tmp"))
        {
            try
            {
                freed += new FileInfo(tmp).Length;
                File.Delete(tmp);
            }
            catch
            {
                // Arquivo em uso: ignorar
            }
        }

        return freed;
    }

    /// <summary>
    /// Reinicia o crash.log quando ele passa de <see cref="MaxCrashLogBytes"/>.
    /// Devolve os bytes liberados.
    /// </summary>
    public static long TrimCrashLog()
    {
        var path = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, CrashLogFileName);
        try
        {
            var info = new FileInfo(path);
            if (!info.Exists || info.Length <= MaxCrashLogBytes)
            {
                return 0;
            }

            var size = info.Length;
            info.Delete();
            return size;
        }
        catch
        {
            return 0;
        }
    }

    /// <summary>Formata bytes para exibição (ex.: "12,4 MB").</summary>
    public static string FormatBytes(long bytes)
    {
        string[] units = { "B", "KB", "MB", "GB" };
        double value = bytes;
        int unit = 0;

        while (value >= 1024 && unit < units.Length - 1)
        {
            value /= 1024;
            unit++;
        }

        return $"{value:0.#} {units[unit]}";
    }

    private static long DirectorySize(string path)
    {
        long size = 0;
        try
        {
            foreach (var file in Directory.EnumerateFiles(path, "*", SearchOption.AllDirectories))
            {
                try
                {
                    size += new FileInfo(file).Length;
                }
                catch
                {
                    // Ignorar arquivos inacessíveis
                }
            }
        }
        catch
        {
            // Pasta inacessível: tamanho parcial
        }

        return size;
    }

    private static void TryDeleteDirectory(string path)
    {
        try
        {
            Directory.Delete(path, recursive: true);
        }
        catch
        {
            // WebView2 pode estar em uso por outra instância
        }
    }
}
