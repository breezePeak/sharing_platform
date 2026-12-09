using System;
using System.IO;
using System.Linq;
using System.Net;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Xml;
using System.Xml.Linq;

namespace PushTest
{
    internal sealed class CallbackReceiver : IDisposable
    {
        private const int BodyLimit = 8 * 1024 * 1024;
        private readonly HttpListener listener = new HttpListener();
        private readonly Uri feedback;
        private readonly Uri completion;

        internal CallbackReceiver(Uri feedback, Uri completion)
        {
            if (feedback == null || completion == null || feedback.Equals(completion))
                throw new ArgumentException("请填写两个不同的回调地址。");
            this.feedback = feedback;
            this.completion = completion;
            foreach (var authority in new[] { feedback, completion }.Select(uri => uri.GetLeftPart(UriPartial.Authority)).Distinct())
                listener.Prefixes.Add(authority + "/");
        }

        internal void Start(IProgress<string> log)
        {
            try { listener.Start(); }
            catch (HttpListenerException error)
            {
                throw new InvalidOperationException("无法启动回调监听。请检查端口占用和 Windows HTTP 监听权限。" + error.Message, error);
            }
            log.Report("本机监听 doAsk " + feedback);
            log.Report("本机监听 doComplete " + completion);
        }

        internal async Task Listen(Func<string, XElement, int> acknowledge, CancellationToken cancelled, Func<bool> finished = null)
        {
            using (cancelled.Register(Dispose))
                while (!cancelled.IsCancellationRequested)
                {
                    HttpListenerContext context;
                    try { context = await listener.GetContextAsync().ConfigureAwait(false); }
                    catch (HttpListenerException) { return; }
                    catch (ObjectDisposedException) { return; }
                    await Reply(context, acknowledge, cancelled).ConfigureAwait(false);
                    if (finished != null && finished()) return;
                }
        }

        private async Task Reply(HttpListenerContext context, Func<string, XElement, int> acknowledge, CancellationToken cancelled)
        {
            using (var response = context.Response)
            {
                response.StatusCode = 400;
                try
                {
                    var url = context.Request.Url;
                    var stage = feedback.Equals(url) ? "PRECHECK" : completion.Equals(url) ? "COMPLETE" : "";
                    if (context.Request.HttpMethod != "POST" || stage.Length == 0)
                    {
                        response.StatusCode = 404;
                        return;
                    }
                    using (var buffer = new MemoryStream())
                    {
                        var chunk = new byte[8192];
                        int count;
                        while ((count = await context.Request.InputStream.ReadAsync(chunk, 0, chunk.Length, cancelled).ConfigureAwait(false)) > 0)
                        {
                            if (buffer.Length + count > BodyLimit)
                            {
                                response.StatusCode = 413;
                                return;
                            }
                            buffer.Write(chunk, 0, count);
                        }
                        response.StatusCode = acknowledge(stage, XmlRoot(new UTF8Encoding(false, true).GetString(buffer.ToArray())));
                    }
                }
                catch (ArgumentException) { }
                catch (XmlException) { }
                catch (InvalidOperationException) { }
                catch (IOException) { }
                catch (HttpListenerException) { }
                catch (OperationCanceledException) { }
            }
        }

        internal static XElement XmlRoot(string raw)
        {
            using (var text = new StringReader(raw))
            using (var reader = XmlReader.Create(text, new XmlReaderSettings { DtdProcessing = DtdProcessing.Prohibit, XmlResolver = null }))
            {
                var root = XDocument.Load(reader).Root;
                if (root == null || root.Name != "root") throw new ArgumentException("XML 根节点须为 root。");
                return root;
            }
        }

        internal static string Field(XElement element, string field)
        {
            return ((string)element.Element(field) ?? "").Trim();
        }

        public void Dispose() { listener.Close(); }
    }
}
