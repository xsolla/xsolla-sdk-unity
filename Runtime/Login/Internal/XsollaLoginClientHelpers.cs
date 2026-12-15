using System;
using Newtonsoft.Json;
using Newtonsoft.Json.Linq;
using Xsolla.SDK.Common;

namespace Xsolla.SDK.Login
{
    internal class XsollaLoginClientHelpers
    {
        public const string Tag = "XsollaStoreClientHelpers";
        
        /// <summary>
        /// Reads the error a password call of the Android bridge answers: its <c>message</c>/<c>reason</c> JSON, or, for
        /// anything else such as a failed bridge call, the whole text as the message of an
        /// <see cref="XsollaLoginPasswordErrorReason.Other"/> error. A reason that isn't exactly a value's name, or a
        /// number even in a string, reads as <see cref="XsollaLoginPasswordErrorReason.Other"/>.
        /// </summary>
        public static XsollaLoginPasswordError JsonToPasswordError(string error)
        {
            JObject json;
            try
            {
                json = JToken.Parse(error ?? string.Empty) as JObject;
            }
            catch (JsonException)
            {
                json = null;
            }

            var message = json?["message"];
            if (json == null || message == null || message.Type != JTokenType.String)
            {
                return XsollaLoginPasswordError.Message(error ?? string.Empty);
            }
            else
            {
                var reasonToken = json["reason"];
                var reasonName = reasonToken?.Type == JTokenType.String ? (string)reasonToken : null;
                var reason = reasonName != null && Enum.IsDefined(typeof(XsollaLoginPasswordErrorReason), reasonName)
                    ? (XsollaLoginPasswordErrorReason)Enum.Parse(typeof(XsollaLoginPasswordErrorReason), reasonName)
                    : XsollaLoginPasswordErrorReason.Other;
                return new XsollaLoginPasswordError(reason, (string)message);
            }
        }

        public static XsollaLoginToken JsonToToken(string json)
        {
            return XsollaClientHelpers.FromJson<XsollaLoginToken>(json);
        }
        
        public static XsollaLoginClientWebViewDismissUrl JsonToWebViewDismissUrl(string json)
        {
            return XsollaClientHelpers.FromJson<XsollaLoginClientWebViewDismissUrl>(json);
        }
        
        public static XsollaLoginToken JsonToLoginTokenInfo(string json)
        {
            var token = XsollaClientHelpers.FromJson<XsollaLoginClientTokenInfo>(json);
            var tsExpires = new DateTimeOffset(DateTime.Now.AddSeconds((double)token.expiresIn)).ToUnixTimeSeconds();
            return new XsollaLoginToken(token.accessToken, token.refreshToken, tsExpires);
        }
    }
}