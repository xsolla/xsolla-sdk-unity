#if UNITY_IOS || UNITY_EDITOR
using System;
using System.Runtime.InteropServices;
using Newtonsoft.Json;
using Newtonsoft.Json.Linq;
using Xsolla.SDK.Common;
using Xsolla.SDK.Utils;

namespace Xsolla.SDK.Login
{
    internal class XsollaLoginClientImplIOS : IXsollaLoginClient
    {
        private const string Tag = "XsollaLoginClientImplIOS";

        [DllImport("__Internal")]
        private static extern void _XsollaUnityBridgeLoginWithPassword(string configJson, string username, string password, XsollaClientBridgeHelpersIOS.XsollaUnityBridgeJsonCallbackDelegate callback, Int64 callbackData);

        public void LoginWithPassword(XsollaClientConfiguration configuration, string username, string password, LoginResultFunc onSuccess, Action<XsollaLoginPasswordError> onError)
        {
            XsollaLogger.Debug(Tag, $"{nameof(LoginWithPassword)}: {configuration}");

            RunOnStartThread.Create();

            _XsollaUnityBridgeLoginWithPassword(
                configJson: XsollaClientHelpers.ConfigurationToJson(configuration),
                username: username ?? string.Empty,
                password: password ?? string.Empty,
                callback: XsollaClientBridgeHelpersIOS.OnXsollaUnityBridgeJsonCallback,
                callbackData: XsollaClientBridgeHelpersIOS.CreateCallbackData(nameof(LoginWithPassword),
                    onSuccess: json => onSuccess?.Invoke(XsollaLoginClientHelpers.JsonToLoginTokenInfo(json)),
                    onError: error => onError?.Invoke(XsollaLoginClientHelpers.JsonToPasswordError(error))
                )
            );
        }

        [DllImport("__Internal")]
        private static extern void _XsollaUnityBridgeRegister(string configJson, string username, string password, string email, string argsJson, XsollaClientBridgeHelpersIOS.XsollaUnityBridgeJsonCallbackDelegate callback, Int64 callbackData);

        public void Register(XsollaClientConfiguration configuration, string username, string password, string email, XsollaLoginClientRegisterArgs args, Action onSuccess, Action<XsollaLoginPasswordError> onError)
        {
            XsollaLogger.Debug(Tag, $"{nameof(Register)}: {configuration}");

            RunOnStartThread.Create();

            _XsollaUnityBridgeRegister(
                configJson: XsollaClientHelpers.ConfigurationToJson(configuration),
                username: username ?? string.Empty,
                password: password ?? string.Empty,
                email: email ?? string.Empty,
                argsJson: RegisterArgsToJson(args),
                callback: XsollaClientBridgeHelpersIOS.OnXsollaUnityBridgeJsonCallback,
                callbackData: XsollaClientBridgeHelpersIOS.CreateCallbackData(nameof(Register),
                    onSuccess: _ => onSuccess?.Invoke(),
                    onError: error => onError?.Invoke(XsollaLoginClientHelpers.JsonToPasswordError(error))
                )
            );
        }

        [DllImport("__Internal")]
        private static extern void _XsollaUnityBridgeResetPassword(string configJson, string username, XsollaClientBridgeHelpersIOS.XsollaUnityBridgeJsonCallbackDelegate callback, Int64 callbackData);

        public void ResetPassword(XsollaClientConfiguration configuration, string email, Action onSuccess, Action<XsollaLoginPasswordError> onError)
        {
            XsollaLogger.Debug(Tag, $"{nameof(ResetPassword)}: {configuration}");

            RunOnStartThread.Create();

            _XsollaUnityBridgeResetPassword(
                configJson: XsollaClientHelpers.ConfigurationToJson(configuration),
                username: email ?? string.Empty,
                callback: XsollaClientBridgeHelpersIOS.OnXsollaUnityBridgeJsonCallback,
                callbackData: XsollaClientBridgeHelpersIOS.CreateCallbackData(nameof(ResetPassword),
                    onSuccess: _ => onSuccess?.Invoke(),
                    onError: error => onError?.Invoke(XsollaLoginClientHelpers.JsonToPasswordError(error))
                )
            );
        }

        [DllImport("__Internal")]
        private static extern void _XsollaUnityBridgeResendConfirmationLink(string configJson, string username, XsollaClientBridgeHelpersIOS.XsollaUnityBridgeJsonCallbackDelegate callback, Int64 callbackData);

        public void ResendConfirmationLink(XsollaClientConfiguration configuration, string username, Action onSuccess, Action<XsollaLoginPasswordError> onError)
        {
            XsollaLogger.Debug(Tag, $"{nameof(ResendConfirmationLink)}: {configuration}");

            RunOnStartThread.Create();

            _XsollaUnityBridgeResendConfirmationLink(
                configJson: XsollaClientHelpers.ConfigurationToJson(configuration),
                username: username ?? string.Empty,
                callback: XsollaClientBridgeHelpersIOS.OnXsollaUnityBridgeJsonCallback,
                callbackData: XsollaClientBridgeHelpersIOS.CreateCallbackData(nameof(ResendConfirmationLink),
                    onSuccess: _ => onSuccess?.Invoke(),
                    onError: error => onError?.Invoke(XsollaLoginClientHelpers.JsonToPasswordError(error))
                )
            );
        }

        /// <summary>
        /// The register options for the native bridge: only the ones that are set.
        /// </summary>
        internal static string RegisterArgsToJson(XsollaLoginClientRegisterArgs args)
        {
            var json = new JObject();
            if (args?.acceptConsent != null) json["acceptConsent"] = args.acceptConsent.Value;
            if (args?.promoEmailAgreement != null) json["promoEmailAgreement"] = args.promoEmailAgreement.Value;
            if (!string.IsNullOrEmpty(args?.redirectUri)) json["redirectUri"] = args.redirectUri;
            return json.ToString(Formatting.None);
        }
        
        [DllImport("__Internal")]
        private static extern void _XsollaUnityBridgeLoginWidget(string configJson, XsollaClientBridgeHelpersIOS.XsollaUnityBridgeJsonCallbackDelegate callback, Int64 callbackData);
        public void Login(XsollaClientConfiguration configuration, LoginResultFunc onSuccess, ErrorFunc onError)
        {
            XsollaLogger.Debug(Tag, $"Login: {configuration}");
            
            RunOnStartThread.Create();
            
            _XsollaUnityBridgeLoginWidget(
                configJson: XsollaClientHelpers.ConfigurationToJson(configuration),
                callback: XsollaClientBridgeHelpersIOS.OnXsollaUnityBridgeJsonCallback,
                callbackData: XsollaClientBridgeHelpersIOS.CreateCallbackData( "Login",
                    onSuccess: json => onSuccess?.Invoke(XsollaLoginClientHelpers.JsonToLoginTokenInfo(json)),
                    onError: error => onError?.Invoke(error)
                )
            );
        }
        
        [DllImport("__Internal")]
        private static extern void _XsollaUnityBridgeLoadWidgetAuthToken(string configJson, XsollaClientBridgeHelpersIOS.XsollaUnityBridgeJsonCallbackDelegate callback, Int64 callbackData);
        public void LoginSilently(XsollaClientConfiguration configuration, LoginResultFunc onSuccess, ErrorFunc onError)
        {
            XsollaLogger.Debug(Tag, $"LoginSilently: {configuration}");
            
            RunOnStartThread.Create();
            
            _XsollaUnityBridgeLoadWidgetAuthToken(
                configJson: XsollaClientHelpers.ConfigurationToJson(configuration),
                callback: XsollaClientBridgeHelpersIOS.OnXsollaUnityBridgeJsonCallback,
                callbackData: XsollaClientBridgeHelpersIOS.CreateCallbackData( "LoginSilently",
                    onSuccess: json => onSuccess?.Invoke(XsollaLoginClientHelpers.JsonToLoginTokenInfo(json)),
                    onError: error => onError?.Invoke(error)
                )
            );
        }
        
        [DllImport("__Internal")]
        private static extern void _XsollaUnityBridgeLoginWithSocialAccount(string configJson, string provider, string accountToken, XsollaClientBridgeHelpersIOS.XsollaUnityBridgeJsonCallbackDelegate callback, Int64 callbackData);
        
        public void LoginWithSocialAccount(XsollaClientConfiguration configuration, string provider, string accountToken, LoginResultFunc onSuccess, ErrorFunc onError)
        {
            XsollaLogger.Debug(Tag, $"Login with social account: {configuration}");
            
            RunOnStartThread.Create();
            
            _XsollaUnityBridgeLoginWithSocialAccount(
                configJson: XsollaClientHelpers.ConfigurationToJson(configuration),
                provider: provider,
                accountToken: accountToken,
                callback: XsollaClientBridgeHelpersIOS.OnXsollaUnityBridgeJsonCallback,
                callbackData: XsollaClientBridgeHelpersIOS.CreateCallbackData( "LoginWithSocialAccount",
                    onSuccess: json => onSuccess?.Invoke(XsollaLoginClientHelpers.JsonToLoginTokenInfo(json)),
                    onError: error => onError?.Invoke(error)
                )
            );
        }

        [DllImport("__Internal")]
        private static extern void _XsollaUnityBridgeClearToken(string configJson, XsollaClientBridgeHelpersIOS.XsollaUnityBridgeJsonCallbackDelegate callback, Int64 callbackData);

        public void ClearToken(XsollaClientConfiguration configuration, ClearTokenResultFunc onSuccess,
            ErrorFunc onError)
        {
            XsollaLogger.Debug(Tag, $"ClearToken: {configuration}");
            
            RunOnStartThread.Create();
            
            _XsollaUnityBridgeClearToken(
                configJson: XsollaClientHelpers.ConfigurationToJson(configuration),
                callback: XsollaClientBridgeHelpersIOS.OnXsollaUnityBridgeJsonCallback,
                callbackData: XsollaClientBridgeHelpersIOS.CreateCallbackData( "ClearToken",
                    onSuccess: json => onSuccess?.Invoke(),
                    onError: error => onError?.Invoke(error)
                ));
        }
        
        
        [DllImport("__Internal")]
        private static extern void _XsollaUnityBridgeRefreshToken(string configJson, string accessToken, string refreshToken, int expiresIn, XsollaClientBridgeHelpersIOS.XsollaUnityBridgeJsonCallbackDelegate callback, Int64 callbackData);

        public void RefreshToken(
            XsollaClientConfiguration configuration, XsollaLoginToken token, LoginResultFunc onSuccess, ErrorFunc onError
        ){
            XsollaLogger.Debug(Tag, $"RefreshToken: {configuration}");
            
            RunOnStartThread.Create();
            
            _XsollaUnityBridgeRefreshToken(
                configJson: XsollaClientHelpers.ConfigurationToJson(configuration),
                accessToken: token.accessToken,
                refreshToken: token.refreshToken,
                expiresIn: (int)token.expiresIn, 
                callback: XsollaClientBridgeHelpersIOS.OnXsollaUnityBridgeJsonCallback,
                callbackData: XsollaClientBridgeHelpersIOS.CreateCallbackData( "RefreshToken",
                    onSuccess: json => onSuccess?.Invoke(XsollaLoginClientHelpers.JsonToLoginTokenInfo(json)),
                    onError: error => onError?.Invoke(error)
                ));
        }
        
        
        [DllImport("__Internal")]
        private static extern void _XsollaUnityBridgeGetWebViewDismissUrl(string configJson, XsollaClientBridgeHelpersIOS.XsollaUnityBridgeJsonCallbackDelegate callback, Int64 callbackData);

        public void GetWebViewDismissUrl(
            XsollaClientConfiguration configuration, WebViewDismissUrlFunc onSuccess, ErrorFunc onError
        ){
            XsollaLogger.Debug(Tag, $"GetWebViewDismissUrl: {configuration}");

            RunOnStartThread.Create();

            _XsollaUnityBridgeGetWebViewDismissUrl(
                configJson: XsollaClientHelpers.ConfigurationToJson(configuration),
                callback: XsollaClientBridgeHelpersIOS.OnXsollaUnityBridgeJsonCallback,
                callbackData: XsollaClientBridgeHelpersIOS.CreateCallbackData( "GetWebViewDismissUrl",
                    onSuccess: json => onSuccess?.Invoke(XsollaLoginClientHelpers.JsonToWebViewDismissUrl(json)),
                    onError: error => onError?.Invoke(error)
                ));
        }
    }
}
#endif