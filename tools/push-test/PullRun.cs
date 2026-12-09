using System;
using System.Collections.Generic;
using System.Globalization;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Xml.Linq;

namespace PushTest
{
    internal sealed class PullRun
    {
        private readonly IProgress<string> log;
        private readonly Dictionary<string, PullTask> tasks = new Dictionary<string, PullTask>(StringComparer.Ordinal);

        internal PullRun(IProgress<string> log) { this.log = log; }

        internal async Task Execute(Uri feedback, Uri completion, int seconds, CancellationToken cancelled)
        {
            using (var receiver = new CallbackReceiver(feedback, completion))
            using (var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancelled))
            {
                receiver.Start(log);
                log.Report("监听已就绪。请在平台的「拉取配置」中对目标规则点击「手动扫描」。");
                if (seconds != Timeout.Infinite) timeout.CancelAfter(TimeSpan.FromSeconds(seconds));
                await receiver.Listen(Acknowledge, timeout.Token).ConfigureAwait(false);
            }

            if (tasks.Count == 0)
            {
                log.Report("未收到拉取回调。请核对中心回调地址、监听规则和文件就绪条件。");
                return;
            }
            log.Report(string.Format("监听结束。拉取成功 {0} 个，拒绝或失败 {1} 个，等待完成回调 {2} 个。",
                tasks.Values.Count(task => task.Status == "0"),
                tasks.Values.Count(task => task.Status != null && task.Status != "0"),
                tasks.Values.Count(task => task.Status == null)));
        }

        private int Acknowledge(string stage, XElement body)
        {
            string id = CallbackReceiver.Field(body, "taskId");
            string type = CallbackReceiver.Field(body, "type");
            if (id.Length == 0 || type.Length == 0) return 400;
            PullTask task;
            tasks.TryGetValue(id, out task);
            if (task != null && type != task.Type) return 404;
            return stage == "PRECHECK" ? Precheck(body, id, type, task) : Complete(body, id, type, task);
        }

        private int Precheck(XElement body, string id, string type, PullTask existing)
        {
            var info = body.Element("pullInfo");
            if (info == null) return 404;
            string result = CallbackReceiver.Field(body, "result");
            var list = info.Element("fileList");
            if (list == null || (result != "0" && result != "1")) return 400;
            var files = list.Elements("file").ToArray();
            if (result == "0" && files.Length == 0) return 400;
            foreach (var file in files)
            {
                long size;
                if (CallbackReceiver.Field(file, "path").Length == 0 ||
                    !long.TryParse(CallbackReceiver.Field(file, "sizeBytes"), NumberStyles.None, CultureInfo.InvariantCulture, out size))
                    return 400;
            }

            string fingerprint = Fingerprint(body);
            if (existing != null && existing.Precheck != null) return existing.Precheck == fingerprint ? 204 : 409;
            if (existing != null && result == "1") return 409;
            if (existing == null) tasks.Add(id, existing = new PullTask { Type = type });
            existing.Precheck = fingerprint;
            if (result == "1") existing.Status = "REJECTED";
            log.Report(string.Format("收到回调 doAsk | 拉取 {0} | 类型 {1} | {2} 个文件", id, type, files.Length));
            foreach (var file in files.Take(100))
            {
                string hash = CallbackReceiver.Field(file, "sha256");
                log.Report("文件 " + CallbackReceiver.Field(file, "path") + " | " + CallbackReceiver.Field(file, "sizeBytes")
                    + " 字节" + (hash.Length == 0 ? "" : " | SHA-256 " + hash));
            }
            if (files.Length > 100) log.Report("另有 " + (files.Length - 100) + " 个文件。完整清单已签收。");
            string reason = CallbackReceiver.Field(body, "rejectrason");
            log.Report(result == "0" ? "已签收文件清单。" : "平台预检失败 " + reason);
            return 204;
        }

        private int Complete(XElement body, string id, string type, PullTask task)
        {
            if (task != null && task.Status == "REJECTED") return 404;
            string result = CallbackReceiver.Field(body, "status");
            var list = body.Element("ProductList");
            if (list == null || !new[] { "0", "1", "2", "3" }.Contains(result)) return 400;
            var products = list.Elements("product").ToArray();
            if (result == "0" && (products.Length == 0 || products.Any(p => CallbackReceiver.Field(p, "productPath").Length == 0)))
                return 400;
            string fingerprint = Fingerprint(body);
            if (task != null && task.Completion != null) return task.Completion == fingerprint ? 204 : 409;
            if (task == null) tasks.Add(id, task = new PullTask { Type = type });
            task.Completion = fingerprint;
            task.Status = result;
            log.Report("收到回调 doComplete | 拉取 " + id + " | " + (result == "0" ? "平台报告落地成功" : "状态 " + result));
            foreach (var product in products)
            {
                string path = CallbackReceiver.Field(product, "productPath");
                string reason = CallbackReceiver.Field(product, "reason");
                if (path.Length != 0) log.Report("交付地址 " + path);
                if (reason.Length != 0) log.Report("交付结果 " + reason);
            }
            return 204;
        }

        private static string Fingerprint(XElement body)
        {
            using (var sha = SHA256.Create())
                return Convert.ToBase64String(sha.ComputeHash(Encoding.UTF8.GetBytes(body.ToString(SaveOptions.DisableFormatting))));
        }

        private sealed class PullTask
        {
            internal string Type;
            internal string Precheck;
            internal string Completion;
            internal string Status;
        }
    }
}
