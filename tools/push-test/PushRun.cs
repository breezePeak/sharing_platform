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
        private bool reusedTask;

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

        internal static string CreateNotice(string type, XElement[] products)
        {
            return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" + new XElement("root",
                new XElement("taskId", "push-test-" + Guid.NewGuid().ToString("D")),
                new XElement("type", type), new XElement("fileCount", products.Length),
                new XElement("createTime", DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss", CultureInfo.InvariantCulture)),
                new XElement("productList", products)).ToString(SaveOptions.DisableFormatting);
        }

        internal async Task Execute(Uri platform, string callerId, Uri feedback, Uri completion, int seconds, CancellationToken cancelled)
        {
            var tasks = new Uri(platform.AbsoluteUri.TrimEnd('/') + "/api/transfers/tasks");
            using (var receiver = feedback == null && completion == null ? null : new CallbackReceiver(feedback, completion))
            using (var client = PlatformClient(callerId))
            using (var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancelled))
            {
                timeout.CancelAfter(TimeSpan.FromSeconds(seconds));
                Task receiving = Task.FromResult(0);
                try
                {
                    if (receiver != null)
                    {
                        receiver.Start(log);
                        receiving = receiver.Listen(Acknowledge, timeout.Token);
                    }
                    log.Report("提交任务 " + taskId);
                    var statusUri = await Submit(client, tasks, timeout.Token).ConfigureAwait(false);
                    log.Report("平台记录号 " + statusUri.Segments.Last());
                    await Follow(client, statusUri, receiver != null && !reusedTask, timeout.Token).ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    if (cancelled.IsCancellationRequested) throw;
                    throw new TimeoutException(timeout.IsCancellationRequested
                        ? "等待超时。已受理的任务可在平台继续查询。" : "平台接口响应超时。");
                }
                finally
                {
                    if (receiver != null) receiver.Dispose();
                }
                await receiving.ConfigureAwait(false);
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
                reusedTask = response.StatusCode == HttpStatusCode.OK;
                if (reusedTask) log.Report("任务已存在，查询原任务和已有通知。");
                return statusUri;
            }
        }

        private async Task Follow(HttpClient client, Uri url, bool localCallback, CancellationToken cancelled)
        {
            string previous = null;
            while (true)
            {
                var task = await Query(client, url, cancelled).ConfigureAwait(false);
                var status = Read(task, "executionStatus");
                var phase = Read(task, "phase");
                var notifications = Rows(task, "notifications");
                var summary = "状态 " + status + " / " + phase;
                if (status == "WAITING_FEEDBACK") summary += " | 文件预检已通过，等回调签收后开始上传";
                if (Value(task, "totalBytes") != null)
                    summary += string.Format(" | 上传 {0}/{1} 字节，已校验 {2} 字节",
                        Value(task, "uploadedBytes") ?? 0, Value(task, "totalBytes"), Value(task, "verifiedBytes") ?? 0);
                foreach (var notice in notifications)
                    summary += " | " + Read(notice, "stage") + " " + Read(notice, "status");
                if (summary != previous) log.Report(summary);
                previous = summary;

                var stalled = notifications.FirstOrDefault(notice => Read(notice, "status") == "NEEDS_ATTENTION");
                if (stalled != null)
                {
                    if (status == "WAITING_FEEDBACK" && Read(stalled, "stage") == "PRECHECK")
                        throw new InvalidOperationException("文件预检已通过。预检通知重试用尽，尚未上传。请核对平台的回调地址和签收设置。");
                    throw new InvalidOperationException(Read(stalled, "stage") + " 通知重试已耗尽。" + Read(stalled, "last_error"));
                }
                var precheck = Ack(notifications, "PRECHECK", localCallback);
                var complete = Ack(notifications, "COMPLETE", localCallback);
                if (status == "SUCCEEDED" && phase == "COMPLETE" && precheck && complete)
                {
                    if (!callbacks.ContainsKey("COMPLETE")) ReportDelivery(task);
                    log.Report("推送成功，平台已确认预检及完成通知。");
                    return;
                }
                if (status == "REJECTED" && precheck || status == "FAILED" && phase == "COMPLETE" && complete)
                    throw new InvalidOperationException(string.Join(" / ", new[] { status, Read(task, "errorType"),
                        Read(task, "errorDetail") }.Where(value => !string.IsNullOrEmpty(value))));
                if (phase == "COMPLETE" || (status == "REJECTED" && Ack(notifications, "PRECHECK", false)))
                    throw new InvalidOperationException(localCallback ? "平台已完成，但本工具未收到匹配的回调。请核对实际通知地址。"
                        : "平台已结束，查询结果缺少匹配的通知确认。");
                await Task.Delay(1000, cancelled).ConfigureAwait(false);
            }
        }

        private bool Ack(IEnumerable<Dictionary<string, object>> notifications, string stage, bool localCallback)
        {
            return (!localCallback || callbacks.ContainsKey(stage)) &&
                notifications.Any(notice => Read(notice, "stage") == stage && Read(notice, "status") == "ACKED");
        }

        private void ReportDelivery(Dictionary<string, object> task)
        {
            var canonical = Read(task, "canonicalRequest");
            if (canonical.Length == 0) return;
            var scope = Json(canonical);
            var code = Read(scope, "sourceCode");
            if (code.Length == 0) code = Read(task, "callerId");
            var root = Read(scope, "targetPath") + "/" + code + "/" + Read(task, "taskRecordId");
            foreach (var product in Rows(task, "products"))
                log.Report("交付路径 " + root + "/" + Read(product, "product_id"));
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
                log.Report("收到回调 " + label + " / " + result + (reason.Length == 0 ? "" : " / " + reason));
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
            return new InvalidOperationException(method + " " + (int)response.StatusCode + " " +
                (Value(data, "code") ?? response.ReasonPhrase));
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
