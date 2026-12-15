#if UNITY_STANDALONE || UNITY_WEBGL || UNITY_EDITOR //&& DISABLED_TMP
using System;
using JetBrains.Annotations;
using UnityEngine;
using Xsolla.Auth;
using Xsolla.Core;
using Xsolla.SDK.Common;
using Xsolla.SDK.Utils;

namespace Xsolla.SDK.Login
{
    internal class XsollaLoginClientImplStandalone : IXsollaLoginClient
    {
        private const string Tag = "XsollaLoginClientImplSDK";
        private XsollaSettings _settings;

        /// <summary>
        /// Revokes a refresh token on the server: <see cref="XsollaAuth.RevokeRefreshToken"/>, or a stand-in in tests.
        /// </summary>
        private readonly Action<string, Action, Action<Error>> _revokeRefreshToken;

        public XsollaLoginClientImplStandalone() : this(XsollaAuth.RevokeRefreshToken) { }

        internal XsollaLoginClientImplStandalone(Action<string, Action, Action<Error>> revokeRefreshToken)
        {
            _revokeRefreshToken = revokeRefreshToken;
        }

        public void Login(XsollaClientConfiguration configuration, LoginResultFunc onSuccess, ErrorFunc onError)
        {
            _settings = FillFromConfiguration(configuration);

            XsollaLogger.Debug(Tag, "Login");

            LoginSilently(configuration, onSuccess: onSuccess, onError: error =>
            {
                XsollaLogger.Debug(Tag, $"Silent login unavailable ({error}); falling back to widget auth");

                var locale = configuration.GetCurrentLocale();
                XsollaLogger.Debug(Tag, $"CurrentLocale: {(string.IsNullOrEmpty(locale?.ToString()) ? "(not set)" : locale.ToString())}");

                // In Editor there is no way to use login widget, try to login with device ID
                if (Application.isEditor && string.IsNullOrEmpty(EditorProvider.Handler?.DeeplinkUrl))
                {
                    XsollaAuth.AuthViaDeviceID(
                        _settings,
                        onSuccess: () =>
                        {
                            XsollaLogger.Debug(Tag, "Login onSuccess");
                            onSuccess?.Invoke(TokenCurrent(_settings));
                        },
                        onError: error =>
                        {
                            XsollaLogger.Debug(Tag, $"Authenticate onError {error}");
                            onError?.Invoke(error.ToString());
                        }
                    );
                    return;
                }

                // If silent login failed, try to login with widget
                XsollaAuth.AuthWithXsollaWidget(
                    _settings,
                    onSuccess: () =>
                    {
                        XsollaLogger.Debug(Tag, "Login onSuccess");
                        onSuccess?.Invoke(TokenCurrent(_settings));
                    },
                    onError: error =>
                    {
                        XsollaLogger.Debug(Tag, $"Login onError {error}");
                        onError?.Invoke(error.ToString());
                    },
                    onCancel: () =>
                    {
                        XsollaLogger.Debug(Tag, "Login onCancel");
                        onError?.Invoke("Cancel");
                    },
                    locale: locale?.ToString()
                );
            });
        }

        public void LoginSilently(XsollaClientConfiguration configuration, LoginResultFunc onSuccess, ErrorFunc onError)
        {
            _settings = FillFromConfiguration(configuration);

            XsollaLogger.Debug(Tag, "LoginSilently");

            XsollaAuth.AuthViaXsollaLauncher(
                _settings,
                onSuccess: () =>
                {
                    XsollaLogger.Debug(Tag, "Authenticate Via Launcher onSuccess");
                    onSuccess?.Invoke(TokenCurrent(_settings));
                },
                onError: error =>
                {
                    XsollaLogger.Debug(Tag, $"Launcher auth not available ({error}); trying saved token");

                    XsollaAuth.AuthBySavedToken(
                        _settings,
                        onSuccess: () =>
                        {
                            XsollaLogger.Debug(Tag, "Authenticate By Saved Token onSuccess");
                            onSuccess?.Invoke(TokenCurrent(_settings));
                        },
                        onError: error =>
                        {
                            XsollaLogger.Debug(Tag, $"Saved token unavailable ({error})");
                            onError?.Invoke($"Failed to login silently ({error})");
                        }
                    );
                }
            );
        }

        public void LoginWithSocialAccount(XsollaClientConfiguration configuration, string provider, string accountToken, LoginResultFunc onSuccess, ErrorFunc onError)
        {
            _settings = FillFromConfiguration(configuration);

            XsollaAuth.AuthWithSocialNetworkAccessToken(
                _settings,
                accessToken: accountToken, accessTokenSecret: null, openId: null,
                provider: provider,
                onSuccess: () =>
                {
                    XsollaLogger.Debug(Tag, "LoginWithXsollaAccount onSuccess");
                    onSuccess?.Invoke(TokenCurrent(_settings));
                },
                onError: error =>
                {
                    XsollaLogger.Debug(Tag, $"LoginWithXsollaAccount onError {error}");
                    onError?.Invoke(error.ToString());
                }
            );
        }

        public void LoginWithPassword(XsollaClientConfiguration configuration, string username, string password, LoginResultFunc onSuccess, Action<XsollaLoginPasswordError> onError)
        {
            _settings = FillFromConfiguration(configuration);

            XsollaLogger.Debug(Tag, "LoginWithPassword");

            XsollaAuth.SignIn(
                _settings,
                username: username,
                password: password,
                onSuccess: () =>
                {
                    XsollaLogger.Debug(Tag, "LoginWithPassword onSuccess");
                    onSuccess?.Invoke(TokenCurrent(_settings));
                },
                onError: error =>
                {
                    XsollaLogger.Debug(Tag, $"LoginWithPassword onError {error}");
                    onError?.Invoke(XsollaLoginPasswordError.FromLoginApiErrorCode(error.errorCode, error.ToString()));
                }
            );
        }

        public void Register(XsollaClientConfiguration configuration, string username, string password, string email, XsollaLoginClientRegisterArgs args, Action onSuccess, Action<XsollaLoginPasswordError> onError)
        {
            _settings = FillFromConfiguration(configuration);

            XsollaLogger.Debug(Tag, "Register");

            XsollaAuth.Register(
                _settings,
                username: username,
                password: password,
                email: email,
                onSuccess: () => onSuccess?.Invoke(),
                onError: error =>
                {
                    XsollaLogger.Debug(Tag, $"Register onError {error}");
                    onError?.Invoke(XsollaLoginPasswordError.FromLoginApiErrorCode(error.errorCode, error.ToString()));
                },
                redirectUri: args.redirectUri,
                locale: configuration.GetCurrentLocale()?.nativeCode,
                acceptConsent: args.acceptConsent,
                promoEmailAgreement: args.promoEmailAgreement
            );
        }

        public void ResetPassword(XsollaClientConfiguration configuration, string email, Action onSuccess, Action<XsollaLoginPasswordError> onError)
        {
            _settings = FillFromConfiguration(configuration);

            XsollaLogger.Debug(Tag, "ResetPassword");

            XsollaAuth.ResetPassword(
                _settings,
                email: email,
                onSuccess: () => onSuccess?.Invoke(),
                onError: error =>
                {
                    XsollaLogger.Debug(Tag, $"ResetPassword onError {error}");
                    onError?.Invoke(XsollaLoginPasswordError.FromLoginApiErrorCode(error.errorCode, error.ToString()));
                },
                locale: configuration.GetCurrentLocale()?.nativeCode
            );
        }

        public void ResendConfirmationLink(XsollaClientConfiguration configuration, string username, Action onSuccess, Action<XsollaLoginPasswordError> onError)
        {
            _settings = FillFromConfiguration(configuration);

            XsollaLogger.Debug(Tag, "ResendConfirmationLink");

            XsollaAuth.ResendConfirmationLink(
                _settings,
                username: username,
                onSuccess: () => onSuccess?.Invoke(),
                onError: error =>
                {
                    XsollaLogger.Debug(Tag, $"ResendConfirmationLink onError {error}");
                    onError?.Invoke(XsollaLoginPasswordError.FromLoginApiErrorCode(error.errorCode, error.ToString()));
                },
                locale: configuration.GetCurrentLocale()?.nativeCode
            );
        }

        public void ClearToken(XsollaClientConfiguration configuration, ClearTokenResultFunc onSuccess, ErrorFunc onError)
        {
            _settings = FillFromConfiguration(configuration);

            var token = _settings.XsollaToken;

            // The store shares the saved session, and bills through a device ID one: discarding or revoking it would fail
            // the store's next refresh. A device ID sign-in returns the same user anyway, as the native SDKs do.
            if (token.IsBasedOnDeviceId)
            {
                XsollaLogger.Debug(Tag, "ClearToken: the saved session is based on device ID, so it is kept");
                onSuccess?.Invoke();
            }
            else
            {
                var refreshToken = token.RefreshToken;
                token.DeleteSavedInstance();

                // The session is already gone on this device, so a failed revoke only leaves its refresh token valid on
                // the server until it expires, and the sign-out still succeeds.
                if (string.IsNullOrEmpty(refreshToken))
                {
                    XsollaLogger.Debug(Tag, "ClearToken: the session holds no refresh token, so there is none to revoke");
                    onSuccess?.Invoke();
                }
                else
                {
                    _revokeRefreshToken(
                        refreshToken,
                        () =>
                        {
                            XsollaLogger.Debug(Tag, "ClearToken: revoked the session's refresh token");
                            onSuccess?.Invoke();
                        },
                        error =>
                        {
                            XsollaLogger.Warning(Tag, $"ClearToken: failed to revoke the session's refresh token: {error}");
                            onSuccess?.Invoke();
                        }
                    );
                }
            }
        }

        public bool CanRefreshToken =>
            _settings.HasOAuthClientId &&
            !string.IsNullOrEmpty(_settings.XsollaToken.RefreshToken);

        public void RefreshToken(XsollaClientConfiguration configuration, XsollaLoginToken token, LoginResultFunc onSuccess, ErrorFunc onError)
        {
            _settings = FillFromConfiguration(configuration);

            // FillFromConfiguration hydrates the token from PlayerPrefs. If the caller supplied
            // a fresher token explicitly, it wins — they may hold a pair newer than what's on disk.
            // IsBasedOnDeviceId is preserved from the loaded instance because XsollaLoginToken
            // doesn't carry that flag.
            if (!string.IsNullOrEmpty(token?.refreshToken))
                _settings.XsollaToken.Create(token.accessToken, token.refreshToken, isBasedOnDeviceId: _settings.XsollaToken.IsBasedOnDeviceId);

            if (_settings.HasOAuthClientId) {
                if (!string.IsNullOrEmpty(_settings.XsollaToken.RefreshToken)) {
                    XsollaAuth.RefreshToken(
                        _settings,
                        onSuccess: () => {
                            XsollaLogger.Debug(Tag, $"Refresh onSuccess: accessToken={LogRedaction.Tail(_settings.XsollaToken.AccessToken)}");
                            XsollaLogger.Debug(Tag, $"Refresh onSuccess: refreshToken={LogRedaction.Tail(_settings.XsollaToken.RefreshToken)}");
                            XsollaLogger.Debug(Tag, $"Refresh onSuccess: expirationTime={_settings.XsollaToken.ExpirationTime}");

                            onSuccess?.Invoke(TokenCurrent(_settings));
                        },
                        onError: err => {
                            XsollaLogger.Debug(Tag, $"Refresh onError {err}");
                            onError?.Invoke(err.ToString());
                        }
                    );
                } else {
                    onError?.Invoke("Refresh token is absent, cannot initiate the access token refresh.");
                }
            } else {
                onError?.Invoke("The access token refresh requires OAuth2 authentication.");
            }
        }

        private static XsollaSettings FillFromConfiguration(XsollaClientConfiguration configuration)
        {
            Info.SDK_NAME = Common.Constants.SDK_NAME;
            Info.SDK_VERSION = Common.Constants.SDK_VERSION;

            var settings = new XsollaSettings
            {
                LogLevel = configuration.logLevel switch
                {
                    XsollaLogLevel.Debug => LogLevel.InfoWarningsErrors,
                    XsollaLogLevel.Warning => LogLevel.WarningsErrors,
                    _ => LogLevel.Errors
                }
            };

            XDebug.SetLogLevel(settings.LogLevel);
            LogRedaction.IsEnabled = configuration.secretsObfuscated;

            var callback = XsollaLogger.GetOnLogCallback();
            if (callback != null) {
                XDebug.SetOnLogCallback( (lvl, msg) =>
                {
                    callback?.Invoke(
                        lvl switch
                        {
                            LogLevel.InfoWarningsErrors => XsollaLogLevel.Debug,
                            LogLevel.WarningsErrors => XsollaLogLevel.Warning,
                            LogLevel.Errors => XsollaLogLevel.Error,
                            _ => XsollaLogLevel.None
                        },
                        msg
                    );
                });
            }

            settings.StoreProjectId = configuration.settings.projectId.ToString();
            settings.IsSandbox = configuration.sandbox;
            settings.LoginId = configuration.settings.loginId;
            settings.OAuthClientId = configuration.settings.oauthClientId;

            settings.InAppBrowserEnabled = false;

            // Methods like RefreshToken read directly from XsollaToken without going
            // through AuthBySavedToken, so hydrate from PlayerPrefs here. Idempotent.
            settings.XsollaToken.TryLoadInstance();

            return settings;
        }

        [NotNull]
        static XsollaLoginToken TokenCurrent(XsollaSettings settings) => new XsollaLoginToken(
            accessToken: settings.XsollaToken.AccessToken,
            refreshToken: settings.XsollaToken.RefreshToken,
            expirationDate: settings.HasOAuthClientId ? settings.XsollaToken.ExpirationTime : 0
        );

    }
}

#endif
