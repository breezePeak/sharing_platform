using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Xml.Linq;

namespace PushTest
{
    internal sealed class PushRun
    {
        internal const string DefaultFeedback = "http://127.0.0.1:8787/restful/cloudyingyong/doAsk";
        internal const string DefaultCompletion = "http://127.0.0.1:8787/restful/cloudyingyong/doComplete";
        private const int TaskSizeLimit = 32 * 1024;
        private readonly string request;
        private readonly IProgress<string> log;
        private readonly ConcurrentDictionary<string, string> callbacks = new ConcurrentDictionary<string, string>();
        private readonly string taskId;
        private readonly string type;
        private readonly string[] productIds;

        internal PushRun(string request, IProgress<string> log)
        {
            if (Encoding.UTF8.GetByteCount(request) > TaskSizeLimit) throw new ArgumentException("任务通知单超过 32 KiB。");
            var root = CallbackReceiver.XmlRoot(request);
            taskId = CallbackReceiver.Field(root, "taskId");
            type = CallbackReceiver.Field(root, "type");
            var products = root.Element("productList");
            productIds = products == null ? new string[0] : products.Elements("product").Select(p => CallbackReceiver.Field(p, "productId")).ToArray();
            if (taskId.Length == 0 || type.Length == 0 || productIds.Length == 0)
                throw new ArgumentException("任务通知单须包含 taskId、type 和 productList。");
            this.request = request;
            this.log = log;
        }

        internal static string ReadNotice(string path)
        {
            using (var file = File.OpenRead(path))
            {
                if (file.Length > TaskSizeLimit) throw new ArgumentException("任务通知单超过 32 KiB。");
                using (var reader = new StreamReader(file, new UTF8Encoding(false, true), false))
                {
                    var raw = reader.ReadToEnd();
                    return raw.TrimStart('\uFEFF');
                }
            }
        }

        internal static string CreateNotice(string type, XElement[] products, string routeVersion = null)
        {
            var root = new XElement("root",
                new XElement("taskId", "push-test-" + Guid.NewGuid().ToString("D")),
                new XElement("type", type), new XElement("fileCount", products.Length),
                new XElement("createTime", DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss", CultureInfo.InvariantCulture)),
                routeVersion == null ? null : new XElement("routeVersion", routeVersion),
                new XElement("productList", products));
            return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                (routeVersion == null ? root.ToString(SaveOptions.DisableFormatting) : Environment.NewLine + root.ToString());
        }

        internal static string CreateSelectedNotice(string type, string routeVersion, IEnumerable<string> paths)
        {
            if (string.IsNullOrWhiteSpace(routeVersion)) throw new ArgumentException("仓库目录缺少路由版本。");
            var files = paths.OrderBy(path => path, StringComparer.Ordinal).ToArray();
            if (files.Length == 0 || files.Length > 1000)
                throw new ArgumentException("请选择 1 至 1000 个文件。");
            if (files.Distinct(StringComparer.OrdinalIgnoreCase).Count() != files.Length)
                throw new ArgumentException("所选文件中存在仅大小写不同的路径。");
            var product = new XElement("product",
                new XElement("productId", Guid.NewGuid().ToString("D")),
                new XElement("productName", "仓库文件（" + files.Length + " 个）"),
                new XElement("productPath", "."),
                new XElement("fileList", files.Select(path => new XElement("file", path))));
            var notice = CreateNotice(type, new[] { product }, routeVersion);
            if (Encoding.UTF8.GetByteCount(notice) > TaskSizeLimit)
                throw new ArgumentException("任务通知单超过 32 KiB，请减少本次选择的文件。");
            return notice;
        }

        internal static void SaveNotice(string path, string notice)
        {
            File.WriteAllText(path, notice, new UTF8Encoding(false));
        }

        internal static async Task<Dictionary<string, object>> BrowseRepository(Uri platform, string callerId,
            string type, string path, CancellationToken cancelled, bool recursive = false)
        {
            var url = new Uri(platform.AbsoluteUri.TrimEnd('/') + "/api/transfers/push-source-tree?recursive=" + (recursive ? "true" : "false") +
                "&sourceCode=" + Uri.EscapeDataString(type) + "&path=" + Uri.EscapeDataString(path));
            using (var client = PlatformClient(callerId))
                return await Query(client, url, cancelled).ConfigureAwait(false);
        }

        internal static async Task<Dictionary<string, Dictionary<string, object>>> LoadProductTypes(Uri platform, string callerId)
        {
            var url = new Uri(platform.AbsoluteUri.TrimEnd('/') + "/api/transfers/push-product-types");
            using (var client = PlatformClient(callerId))
            {
                var result = await Query(client, url, CancellationToken.None).ConfigureAwait(false);
                var rows = Value(result, "productTypes") as object[];
                if (rows == null) throw new InvalidOperationException("平台未返回产品类别列表。");
                return rows.Cast<Dictionary<string, object>>().ToDictionary(row => Read(row, "sourceCode"), StringComparer.Ordinal);
            }
        }

        internal static Dictionary<string, object>[] RepositoryEntries(Dictionary<string, object> result,
            string directory, bool recursive, out string version)
        {
            version = Read(result, "routeVersion");
            var entries = Value(result, "entries") as object[];
            if (version.Length == 0 || entries == null)
                throw new InvalidOperationException("平台未返回有效的仓库目录。");
            var rows = entries.Cast<Dictionary<string, object>>().ToArray();
            var prefix = directory.Length == 0 ? "" : directory + "/";
            foreach (var entry in rows)
            {
                var path = Read(entry, "path");
                var kind = Read(entry, "type");
                if (!path.StartsWith(prefix, StringComparison.Ordinal) || path.Length <= prefix.Length
                    || (!recursive && path.IndexOf('/', prefix.Length) >= 0) || (kind != "DIRECTORY" && kind != "FILE"))
                    throw new InvalidOperationException("平台返回了无效的仓库条目。");
            }
            return rows;
        }

        internal static async Task<string> CreateFolderNotice(Uri platform, string callerId, string type,
            string[] folders, CancellationToken cancelled)
        {
            string version = null;
            var files = new HashSet<string>(StringComparer.Ordinal);
            foreach (var folder in folders)
            {
                if (folders.Any(parent => parent != folder && (parent.Length == 0 || folder.StartsWith(parent + "/", StringComparison.Ordinal))))
                    continue;
                var result = await BrowseRepository(platform, callerId, type, folder, cancelled, true).ConfigureAwait(false);
                string currentVersion;
                var entries = RepositoryEntries(result, folder, true, out currentVersion);
                if (version != null && version != currentVersion)
                    throw new InvalidOperationException("仓库路由已变更，请重新查看任务单 XML。");
                version = currentVersion;
                files.UnionWith(entries.Where(entry => Read(entry, "type") == "FILE").Select(entry => Read(entry, "path")));
            }
            cancelled.ThrowIfCancellationRequested();
            if (files.Count == 0) throw new ArgumentException("所选文件夹没有可推送的文件。");
            return CreateSelectedNotice(type, version, files);
        }

        internal async Task Execute(Uri platform, string callerId, Uri feedback, Uri completion, int seconds, CancellationToken cancelled)
        {
            var tasks = new Uri(platform.AbsoluteUri.TrimEnd('/') + "/api/transfers/tasks");
            using (var receiver = feedback == null && completion == null ? null : new CallbackReceiver(feedback, completion))
            using (var client = PlatformClient(callerId))
            using (var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancelled))
            {
                timeout.CancelAfter(TimeSpan.FromSeconds(seconds));
                Task receiving = null;
                try
                {
                    if (receiver != null)
                    {
                        receiver.Start(log);
                        receiving = receiver.Listen(Acknowledge, timeout.Token, CallbackFinished);
                    }
                    log.Report("提交任务 " + taskId);
                    var statusUri = await Submit(client, tasks, timeout.Token).ConfigureAwait(false);
                    log.Report("平台记录号 " + statusUri.Segments.Last());
                    if (receiving == null)
                    {
                        log.Report("任务单已受理，由配置的接收方签收回调。");
                        return;
                    }
                    await receiving.ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    if (cancelled.IsCancellationRequested) throw;
                    throw new TimeoutException("平台任务单接口响应超时。");
                }
                if (!CallbackFinished())
                {
                    cancelled.ThrowIfCancellationRequested();
                    var name = callbacks.ContainsKey("PRECHECK") ? "doComplete" : "doAsk";
                    throw new InvalidOperationException((timeout.IsCancellationRequested ? "等待超时" : "回调监听已结束") +
                        "，未收到 " + name + "。请核对平台配置的中心回调地址和任务详情。");
                }
                string result;
                if (callbacks.TryGetValue("COMPLETE", out result))
                    log.Report(result == "0" ? "推送成功，已签收完成回调。" : "推送未成功，完成回调状态 " + result + "。");
            }
        }

        private static HttpClient PlatformClient(string callerId)
        {
            var client = new HttpClient(new HttpClientHandler { AllowAutoRedirect = false }) { Timeout = TimeSpan.FromSeconds(10) };
            if (!string.IsNullOrEmpty(callerId)) client.DefaultRequestHeaders.Add("X-Caller-Id", callerId);
            return client;
        }

        private async Task<Uri> Submit(HttpClient client, Uri tasks, CancellationToken cancelled)
        {
            using (var content = new StringContent(request, Encoding.UTF8, "application/xml"))
            using (var response = await client.PostAsync(tasks, content, cancelled).ConfigureAwait(false))
            {
                if (!response.IsSuccessStatusCode) throw await StatusError(response, HttpMethod.Post).ConfigureAwait(false);
                var location = response.Headers.Location;
                var statusUri = location == null ? null : new Uri(tasks, location);
                if (statusUri == null || statusUri.GetLeftPart(UriPartial.Authority) != tasks.GetLeftPart(UriPartial.Authority)
                    || statusUri.UserInfo.Length != 0 || statusUri.Query.Length != 0 || statusUri.Fragment.Length != 0
                    || !statusUri.AbsolutePath.StartsWith(tasks.AbsolutePath + "/", StringComparison.Ordinal)
                    || statusUri.Segments.Length != tasks.Segments.Length + 1)
                    throw new InvalidOperationException("平台已响应，但未提供有效的任务查询地址。请使用支持 XML 联调工具的新版平台。");
                if (response.StatusCode == HttpStatusCode.OK)
                    log.Report("任务已存在。已送达的回调通常不会再次发送，可在平台查看原任务。");
                return statusUri;
            }
        }

        private bool CallbackFinished()
        {
            string result;
            return callbacks.ContainsKey("COMPLETE") || (callbacks.TryGetValue("PRECHECK", out result) && result == "1");
        }

        private int Acknowledge(string stage, XElement body)
        {
            if (body.Element("pullInfo") != null || CallbackReceiver.Field(body, "taskId") != taskId
                || CallbackReceiver.Field(body, "type") != type) return 404;
            var isFeedback = stage == "PRECHECK";
            var result = CallbackReceiver.Field(body, isFeedback ? "result" : "status");
            var allowed = isFeedback ? new[] { "0", "1" } : new[] { "0", "1", "2", "3" };
            if (!allowed.Contains(result)) return 400;
            var products = body.Element("ProductList");
            if (!isFeedback && (products == null ||
                !products.Elements("product").Select(product => CallbackReceiver.Field(product, "productId")).SequenceEqual(productIds))) return 400;
            if (callbacks.TryAdd(stage, result))
            {
                var label = isFeedback ? "doAsk" : "doComplete";
                var reason = isFeedback ? CallbackReceiver.Field(body, "rejectrason") : "";
                var summary = result;
                if (isFeedback) summary = result == "0" ? "预检通过，等待完成回调" : "预检被拒";
                log.Report("收到回调 " + label + " / " + summary + (reason.Length == 0 ? "" : " / " + reason));
                if (!isFeedback && result == "0")
                    foreach (var product in products.Elements("product"))
                        log.Report("交付路径 " + CallbackReceiver.Field(product, "productPath"));
            }
            return 204;
        }

        private static async Task<Dictionary<string, object>> Query(HttpClient client, Uri url, CancellationToken cancelled)
        {
            using (var message = new HttpRequestMessage(HttpMethod.Get, url))
            {
                message.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
                using (var response = await client.SendAsync(message, cancelled).ConfigureAwait(false))
                {
                    if (!response.IsSuccessStatusCode) throw await StatusError(response, HttpMethod.Get).ConfigureAwait(false);
                    return Json(await response.Content.ReadAsStringAsync().ConfigureAwait(false));
                }
            }
        }

        private static async Task<InvalidOperationException> StatusError(HttpResponseMessage response, HttpMethod method)
        {
            Dictionary<string, object> data = null;
            var raw = await response.Content.ReadAsStringAsync().ConfigureAwait(false);
            try { data = Json(raw); }
            catch (ArgumentException) { }
            catch (InvalidOperationException) { }
            var code = Read(data, "code");
            var detail = code == "ROUTE_VERSION_CHANGED" ? "。请重新打开仓库目录并选择。"
                : code == "SOURCE_TREE_LIMIT" ? "。所选文件夹超出目录扫描上限，请缩小选择范围。" : "";
            return new InvalidOperationException(method + " " + (int)response.StatusCode + " " +
                (code.Length == 0 ? response.ReasonPhrase : code) + detail);
        }

        internal static Dictionary<string, object> Json(string raw)
        {
            var data = new JavaScriptSerializer { MaxJsonLength = 8 * 1024 * 1024 }.DeserializeObject(raw) as Dictionary<string, object>;
            if (data == null) throw new ArgumentException("JSON 对象格式无效。");
            return data;
        }

        internal static string Serialize(object value)
        {
            return new JavaScriptSerializer().Serialize(value);
        }

        internal static object Value(Dictionary<string, object> value, string key)
        {
            object entry;
            return value != null && value.TryGetValue(key, out entry) ? entry : null;
        }

        internal static string Read(Dictionary<string, object> value, string key)
        {
            return Convert.ToString(Value(value, key), CultureInfo.InvariantCulture);
        }

        internal static IEnumerable<Dictionary<string, object>> Rows(Dictionary<string, object> value, string key)
        {
            return (Value(value, key) as object[] ?? new object[0]).OfType<Dictionary<string, object>>();
        }
    }
}
