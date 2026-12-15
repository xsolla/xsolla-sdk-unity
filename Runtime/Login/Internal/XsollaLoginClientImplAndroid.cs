#if UNITY_ANDROID || UNITY_EDITOR
using System;
using Xsolla.SDK.Common;
using Xsolla.SDK.Utils;

namespace Xsolla.SDK.Login
{
    internal sealed class XsollaLoginClientImplAndroid : IXsollaLoginClient
    {
        private const string Tag = "XsollaLoginClientImplAndroid";

        public void LoginWithPassword(XsollaClientConfiguration configuration, string username, string password, LoginResultFunc onSuccess, Action<XsollaLoginPasswordError> onError)
        {
            XsollaLogger.Debug(Tag, $"{nameof(LoginWithPassword)}: {configuration}");

            RunOnStartThread.Create();

            XsollaClientBridgeHelpersAndroid.JavaCall(
                method: "LoginWithPassword",
                onError: error => onError?.Invoke(XsollaLoginClientHelpers.JsonToPasswordError(error)),
                args: () => new object[] {
                    XsollaClientHelpers.ConfigurationToJson(configuration),
                    username ?? string.Empty,
                    password ?? string.Empty,
                    XsollaClientBridgeHelpersAndroid.CreateCallback(nameof(LoginWithPassword),
                        onSuccess: token => onSuccess?.Invoke(XsollaLoginClientHelpers.JsonToLoginTokenInfo(token)),
                        onError: error => onError?.Invoke(XsollaLoginClientHelpers.JsonToPasswordError(error))
                    )
                }
            );
        }

        public void Register(XsollaClientConfiguration configuration, string username, string password, string email, XsollaLoginClientRegisterArgs args, Action onSuccess, Action<XsollaLoginPasswordError> onError) =>
            NotSupported(nameof(Register), onError);

        public void ResetPassword(XsollaClientConfiguration configuration, string email, Action onSuccess, Action<XsollaLoginPasswordError> onError) =>
            NotSupported(nameof(ResetPassword), onError);

        public void ResendConfirmationLink(XsollaClientConfiguration configuration, string username, Action onSuccess, Action<XsollaLoginPasswordError> onError) =>
            NotSupported(nameof(ResendConfirmationLink), onError);

        /// <summary>
        /// Completes an email + password Xsolla Login call with an error: the native Android SDK has no such call.
        /// </summary>
        private static void NotSupported(string method, Action<XsollaLoginPasswordError> onError)
        {
            XsollaLogger.Warning(Tag, $"{method} is not supported on Android yet");
            onError?.Invoke(XsollaLoginPasswordError.Message($"{method} is not supported on Android yet"));
        }

        public void Login(XsollaClientConfiguration configuration, LoginResultFunc onSuccess, ErrorFunc onError) =>
            LoginImpl(configuration, javaMethodName: "LoginWithWidget", logTag: "Login", onSuccess, onError);

        public void LoginSilently(XsollaClientConfiguration configuration, LoginResultFunc onSuccess, ErrorFunc onError) =>
            LoginImpl(configuration, javaMethodName: "LoginSilently", logTag: "LoginSilently", onSuccess, onError);

        public void LoginWithSocialAccount(XsollaClientConfiguration configuration, string provider, string accountToken, LoginResultFunc onSuccess, ErrorFunc onError)
        {
            XsollaLogger.Debug(Tag, $"[{nameof(LoginWithSocialAccount)}]:\n" +
                $"\tConfiguration: {configuration}\n" +
                $"\tProvider: {provider}\n" +
                $"\tAccountToken: {LogObfuscation.ObfuscateIfEnabled(accountToken)}\n"
            );

            RunOnStartThread.Create();

            XsollaClientBridgeHelpersAndroid.JavaCall(
                method: "LoginWithSocialAccount",
                onError: error => onError?.Invoke(error),
                args: () => new object[] {
                    XsollaClientHelpers.ConfigurationToJson(configuration),
                    provider,
                    accountToken,
                    XsollaClientBridgeHelpersAndroid.CreateCallback( $"{nameof(LoginWithSocialAccount)}",
                        onSuccess: token => {
                            XsollaLogger.Debug(Tag, $"{nameof(LoginWithSocialAccount)} (token={LogObfuscation.ObfuscateJsonIfEnabled(token)})");
                            onSuccess?.Invoke(XsollaLoginClientHelpers.JsonToLoginTokenInfo(token));
                        },
                        onError: error => onError?.Invoke(error)
                    )
                }
            );
        }

        public void ClearToken(XsollaClientConfiguration configuration, ClearTokenResultFunc onSuccess, ErrorFunc onError) =>
            ClearImpl(configuration, javaMethodName: "ClearToken", logTag: nameof(ClearToken), onSuccess, onError);

        public void RefreshToken(
            XsollaClientConfiguration configuration, XsollaLoginToken token, LoginResultFunc onSuccess, ErrorFunc onError
        ){
            XsollaLogger.Debug(Tag, $"RefreshToken: {configuration}");

            RunOnStartThread.Create();

            XsollaClientBridgeHelpersAndroid.JavaCall(
                method: "RefreshToken",
                onError: error => onError?.Invoke(error),
                args: () => new object[] {
                    XsollaClientHelpers.ConfigurationToJson(configuration),
                    XsollaClientHelpers.ToJson(token),
                    XsollaClientBridgeHelpersAndroid.CreateCallback( "RefreshToken",
                        onSuccess: result => {
                            XsollaLogger.Debug(Tag, $"Refreshed token (result={LogObfuscation.ObfuscateJsonIfEnabled(result)})");
                            onSuccess?.Invoke(XsollaLoginClientHelpers.JsonToLoginTokenInfo(result));
                        },
                        onError: error => onError?.Invoke(error)
                    )
                }
            );
        }

        private static void LoginImpl(
            XsollaClientConfiguration configuration, string javaMethodName, string logTag,
            LoginResultFunc onSuccess, ErrorFunc onError
        )
        {
            XsollaLogger.Debug(Tag, $"{logTag}: {configuration}");

            RunOnStartThread.Create();

            XsollaClientBridgeHelpersAndroid.JavaCall(
                method: javaMethodName,
                json: () => XsollaClientHelpers.ConfigurationToJson(configuration),
                logTag: logTag,
                onSuccess: result => onSuccess?.Invoke(XsollaLoginClientHelpers.JsonToLoginTokenInfo(result)),
                onError: error => onError?.Invoke(error)
            );
        }

        private static void ClearImpl(
            XsollaClientConfiguration configuration, string javaMethodName, string logTag,
            ClearTokenResultFunc onSuccess, ErrorFunc onError
        )
        {
            XsollaLogger.Debug(Tag, $"{logTag}: {configuration}");

            RunOnStartThread.Create();

            XsollaClientBridgeHelpersAndroid.JavaCall(
                method: javaMethodName,
                json: () => XsollaClientHelpers.ConfigurationToJson(configuration),
                logTag: logTag,
                onSuccess: _ => onSuccess?.Invoke(),
                onError: error => onError?.Invoke(error)
            );
        }
    }
}
#endif