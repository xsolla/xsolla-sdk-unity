using System;
using Xsolla.SDK.Common;
using Xsolla.SDK.Utils;

namespace Xsolla.SDK.Login
{
    /// <summary>
    /// Main entry point for performing login operations using the Xsolla SDK.
    /// Supports widget-based, silent login, token refresh, and logout via web view or internal SDK flow.
    /// </summary>
    public class XsollaLoginClient
    {
        private const string Tag = "XsollaLoginClient";

        /// <summary>
        /// Internal login implementation (platform-specific).
        /// </summary>
        private readonly IXsollaLoginClient _loginImpl = XsollaLoginClientFactory.Create();

        /// <summary>
        /// Deferred future holding the resolved client configuration or error.
        /// </summary>
        private readonly ISimpleFuture<XsollaClientConfiguration, string> _settingsFuture;

        /// <summary>
        /// Builder class for creating instances of <see cref="XsollaLoginClient"/>.
        /// </summary>
        public class Builder
        {
            private XsollaClientConfiguration _configuration;

            /// <summary>
            /// Creates a new instance of the builder.
            /// </summary>
            public static Builder Create() => new Builder();

            /// <summary>
            /// Sets the configuration object for the login client.
            /// </summary>
            /// <param name="configuration">The client configuration.</param>
            /// <returns>The builder instance for chaining.</returns>
            public Builder SetConfiguration(XsollaClientConfiguration configuration)
            {
                _configuration = configuration;
                return this;
            }

            /// <summary>
            /// Builds and returns the login client using the current configuration.
            /// </summary>
            public XsollaLoginClient Build() => new XsollaLoginClient(_configuration);
        }

        /// <summary>
        /// Private constructor. Use the <see cref="Builder"/> to create instances.
        /// Initializes internal logging, resolves async config if needed.
        /// </summary>
        /// <param name="configuration">Xsolla client configuration object.</param>
        private XsollaLoginClient(XsollaClientConfiguration configuration)
        {
            RunOnStartThread.Create();
            XsollaLogger.Apply(configuration);

            _settingsFuture = SimpleFuture.Create<XsollaClientConfiguration, string>(out var promise);

            if (configuration.delayedTask != null)
            {
                XsollaDelayedConfiguration.Resolve(configuration, RunOnStartThread.Run, promise, Tag);
            }
            else
            {
                promise.Complete(configuration);
            }
        }

        /// <summary>
        /// Gets the resolved client configuration if available.
        /// </summary>
        /// <returns>The <see cref="XsollaClientConfiguration"/> or null if not resolved yet.</returns>
        public XsollaClientConfiguration GetConfiguration()
        {
            if (_settingsFuture.TryGetValue(out var conf))
                return conf;
            return null;
        }

        /// <summary>
        /// Initiates login using the login widget.
        /// </summary>
        /// <param name="completionHandler">Callback invoked with token or error.</param>
        public void Login(Action<XsollaLoginToken, XsollaLoginClientError> completionHandler) =>
            _settingsFuture.OnComplete(
                onError: error => completionHandler?.Invoke(null, XsollaLoginClientError.Message(error)),
                onSuccess: configuration => Login(configuration, completionHandler)
            );

        /// <summary>
        /// Initiates silent login without showing the widget.
        /// </summary>
        /// <param name="completionHandler">Callback invoked with token or error.</param>
        public void LoginSilently(Action<XsollaLoginToken, XsollaLoginClientError> completionHandler) =>
            _settingsFuture.OnComplete(
                onError: error => completionHandler?.Invoke(null, XsollaLoginClientError.Message(error)),
                onSuccess: configuration => LoginSilently(configuration, completionHandler)
            );
        
        /// <summary>
        /// Logs in a user using a social account token from a specified provider.
        /// </summary>
        /// <param name="provider">The name of the social provider (e.g., Facebook, Google).</param>
        /// <param name="token">The authentication token received from the social provider.</param>
        /// <param name="completionHandler">Callback invoked with token or error.</param>
        public void LoginWithSocialAccount(string provider, string token, Action<XsollaLoginToken, XsollaLoginClientError> completionHandler) =>
            _settingsFuture.OnComplete(
                onError: error => completionHandler?.Invoke(null, XsollaLoginClientError.Message(error)),
                onSuccess: configuration => LoginWithSocialAccount(configuration, provider, token, completionHandler)
            );

        /// <summary>
        /// Performs login using the specified configuration.
        /// </summary>
        /// <param name="configuration">The login configuration.</param>
        /// <param name="completionHandler">Callback with login token or error.</param>
        public void Login(
            XsollaClientConfiguration configuration,
            Action<XsollaLoginToken, XsollaLoginClientError> completionHandler
        )
        {
            XsollaLogger.Apply(configuration);

            _loginImpl.Login(configuration,
                onSuccess: token => completionHandler?.Invoke(token, null),
                onError: error => completionHandler?.Invoke(null, XsollaLoginClientError.Message(error))
            );
        }

        /// <summary>
        /// Performs silent login using the specified configuration.
        /// </summary>
        /// <param name="configuration">The login configuration.</param>
        /// <param name="completionHandler">Callback with login token or error.</param>
        public void LoginSilently(
            XsollaClientConfiguration configuration,
            Action<XsollaLoginToken, XsollaLoginClientError> completionHandler
        )
        {
            XsollaLogger.Apply(configuration);

            _loginImpl.LoginSilently(configuration,
                onSuccess: token => completionHandler?.Invoke(token, null),
                onError: error => completionHandler?.Invoke(null, XsollaLoginClientError.Message(error))
            );
        }
        
        /// <summary>
        /// Performs login using a social account token from a specific provider,
        /// using the provided Xsolla client configuration.
        /// </summary>
        /// <param name="configuration">Client configuration containing settings like log level.</param>
        /// <param name="provider">The social provider name (e.g., "facebook", "google").</param>
        /// <param name="token">The authentication token obtained from the provider.</param>
        /// <param name="completionHandler">Callback invoked with token or error.</param>
        public void LoginWithSocialAccount(
            XsollaClientConfiguration configuration, string provider, string token,
            Action<XsollaLoginToken, XsollaLoginClientError> completionHandler
        )
        {
            XsollaLogger.Apply(configuration);

            _loginImpl.LoginWithSocialAccount(configuration, provider, token,
                onSuccess: token => completionHandler?.Invoke(token, null),
                onError: error => completionHandler?.Invoke(null, XsollaLoginClientError.Message(error))
            );
        }

        /// <summary>
        /// Signs the user in to Xsolla Login with a username or email and a password. The session is saved,
        /// so <see cref="LoginSilently(Action{XsollaLoginToken, XsollaLoginClientError})"/> restores it later.
        /// </summary>
        /// <remarks>
        /// Win/Mac/WebGL and Android; iOS completes with an error for now.
        /// Needs an OAuth 2.0 client ID in the configuration.
        /// On Android, one session is kept at a time: a sign-in signs the user out of the Xsolla Login widget session, and
        /// <see cref="Login(Action{XsollaLoginToken, XsollaLoginClientError})"/>,
        /// <see cref="LoginSilently(Action{XsollaLoginToken, XsollaLoginClientError})"/> and
        /// <see cref="RefreshToken(XsollaLoginToken, Action{XsollaLoginToken, XsollaLoginClientError})"/> then restore and
        /// renew the password session instead. Once it can no longer be renewed, <c>LoginSilently</c> and <c>RefreshToken</c>
        /// complete with an error, and <c>Login</c> opens the widget. A widget sign-in signs the user out of the password
        /// session in turn.
        /// </remarks>
        /// <param name="username">Username or email address.</param>
        /// <param name="password">User password.</param>
        /// <param name="completionHandler">Callback invoked with token or error. Its <see cref="XsollaLoginPasswordError.reason"/> names the failures an app can act on.</param>
        public void LoginWithPassword(string username, string password, Action<XsollaLoginToken, XsollaLoginPasswordError> completionHandler) =>
            _settingsFuture.OnComplete(
                onError: error => completionHandler?.Invoke(null, XsollaLoginPasswordError.Message(error)),
                onSuccess: configuration => LoginWithPassword(configuration, username, password, completionHandler)
            );

        /// <summary>
        /// Signs the user in to Xsolla Login with a username or email and a password, using the specified configuration.
        /// </summary>
        /// <remarks>Same as <see cref="LoginWithPassword(string, string, Action{XsollaLoginToken, XsollaLoginPasswordError})"/>.</remarks>
        /// <param name="configuration">The client configuration.</param>
        /// <param name="username">Username or email address.</param>
        /// <param name="password">User password.</param>
        /// <param name="completionHandler">Callback invoked with token or error.</param>
        public void LoginWithPassword(
            XsollaClientConfiguration configuration, string username, string password,
            Action<XsollaLoginToken, XsollaLoginPasswordError> completionHandler
        )
        {
            XsollaLogger.Apply(configuration);

            _loginImpl.LoginWithPassword(configuration, username, password,
                onSuccess: token => completionHandler?.Invoke(token, null),
                onError: error => completionHandler?.Invoke(null, error)
            );
        }

        /// <summary>
        /// Creates an Xsolla Login account and sends a confirmation email to the address. After the user follows
        /// the link from the email, sign them in with <see cref="LoginWithPassword(string, string, Action{XsollaLoginToken, XsollaLoginPasswordError})"/>.
        /// </summary>
        /// <remarks>
        /// Win/Mac/WebGL only for now: Android and iOS complete with an error.
        /// Needs an OAuth 2.0 client ID in the configuration. The email is in the configuration's locale.
        /// </remarks>
        /// <param name="username">Username.</param>
        /// <param name="password">User password.</param>
        /// <param name="email">User email address.</param>
        /// <param name="completionHandler">Callback invoked with <c>null</c> on success, or the error. Its <see cref="XsollaLoginPasswordError.reason"/> names the failures an app can act on.</param>
        public void Register(string username, string password, string email, Action<XsollaLoginPasswordError> completionHandler) =>
            Register(username, password, email, XsollaLoginClientRegisterArgs.Empty, completionHandler);

        /// <summary>
        /// Creates an Xsolla Login account with optional registration arguments, such as the user's consent to
        /// personal data processing, and sends a confirmation email to the address.
        /// </summary>
        /// <remarks>Same as <see cref="Register(string, string, string, Action{XsollaLoginPasswordError})"/>.</remarks>
        /// <param name="username">Username.</param>
        /// <param name="password">User password.</param>
        /// <param name="email">User email address.</param>
        /// <param name="args">Optional registration arguments; <c>null</c> is the same as <see cref="XsollaLoginClientRegisterArgs.Empty"/>.</param>
        /// <param name="completionHandler">Callback invoked with <c>null</c> on success, or the error.</param>
        public void Register(
            string username, string password, string email, XsollaLoginClientRegisterArgs args,
            Action<XsollaLoginPasswordError> completionHandler
        ) =>
            _settingsFuture.OnComplete(
                onError: error => completionHandler?.Invoke(XsollaLoginPasswordError.Message(error)),
                onSuccess: configuration => Register(configuration, username, password, email, args, completionHandler)
            );

        /// <summary>
        /// Creates an Xsolla Login account using the specified configuration.
        /// </summary>
        /// <remarks>Same as <see cref="Register(string, string, string, Action{XsollaLoginPasswordError})"/>.</remarks>
        /// <param name="configuration">The client configuration.</param>
        /// <param name="username">Username.</param>
        /// <param name="password">User password.</param>
        /// <param name="email">User email address.</param>
        /// <param name="completionHandler">Callback invoked with <c>null</c> on success, or the error.</param>
        public void Register(
            XsollaClientConfiguration configuration, string username, string password, string email,
            Action<XsollaLoginPasswordError> completionHandler
        ) =>
            Register(configuration, username, password, email, XsollaLoginClientRegisterArgs.Empty, completionHandler);

        /// <summary>
        /// Creates an Xsolla Login account with optional registration arguments, using the specified configuration.
        /// </summary>
        /// <remarks>Same as <see cref="Register(string, string, string, XsollaLoginClientRegisterArgs, Action{XsollaLoginPasswordError})"/>.</remarks>
        /// <param name="configuration">The client configuration.</param>
        /// <param name="username">Username.</param>
        /// <param name="password">User password.</param>
        /// <param name="email">User email address.</param>
        /// <param name="args">Optional registration arguments; <c>null</c> is the same as <see cref="XsollaLoginClientRegisterArgs.Empty"/>.</param>
        /// <param name="completionHandler">Callback invoked with <c>null</c> on success, or the error.</param>
        public void Register(
            XsollaClientConfiguration configuration, string username, string password, string email,
            XsollaLoginClientRegisterArgs args, Action<XsollaLoginPasswordError> completionHandler
        )
        {
            XsollaLogger.Apply(configuration);

            _loginImpl.Register(configuration, username, password, email, args ?? XsollaLoginClientRegisterArgs.Empty,
                onSuccess: () => completionHandler?.Invoke(null),
                onError: completionHandler
            );
        }

        /// <summary>
        /// Sends the user an email with a link to reset their Xsolla Login password.
        /// </summary>
        /// <remarks>
        /// Win/Mac/WebGL only for now: Android and iOS complete with an error.
        /// The email is in the configuration's locale.
        /// </remarks>
        /// <param name="email">User email address.</param>
        /// <param name="completionHandler">Callback invoked with <c>null</c> on success, or the error. Its <see cref="XsollaLoginPasswordError.reason"/> names the failures an app can act on.</param>
        public void ResetPassword(string email, Action<XsollaLoginPasswordError> completionHandler) =>
            _settingsFuture.OnComplete(
                onError: error => completionHandler?.Invoke(XsollaLoginPasswordError.Message(error)),
                onSuccess: configuration => ResetPassword(configuration, email, completionHandler)
            );

        /// <summary>
        /// Sends the user an email with a link to reset their Xsolla Login password, using the specified configuration.
        /// </summary>
        /// <remarks>Same as <see cref="ResetPassword(string, Action{XsollaLoginPasswordError})"/>.</remarks>
        /// <param name="configuration">The client configuration.</param>
        /// <param name="email">User email address.</param>
        /// <param name="completionHandler">Callback invoked with <c>null</c> on success, or the error.</param>
        public void ResetPassword(
            XsollaClientConfiguration configuration, string email,
            Action<XsollaLoginPasswordError> completionHandler
        )
        {
            XsollaLogger.Apply(configuration);

            _loginImpl.ResetPassword(configuration, email,
                onSuccess: () => completionHandler?.Invoke(null),
                onError: completionHandler
            );
        }

        /// <summary>
        /// Sends the account confirmation email again, for a user who registered with
        /// <see cref="Register(string, string, string, Action{XsollaLoginPasswordError})"/> and has not confirmed yet.
        /// </summary>
        /// <remarks>
        /// Win/Mac/WebGL only for now: Android and iOS complete with an error.
        /// Needs an OAuth 2.0 client ID in the configuration. The email is in the configuration's locale.
        /// </remarks>
        /// <param name="username">Username or email address.</param>
        /// <param name="completionHandler">Callback invoked with <c>null</c> on success, or the error. Its <see cref="XsollaLoginPasswordError.reason"/> names the failures an app can act on.</param>
        public void ResendConfirmationLink(string username, Action<XsollaLoginPasswordError> completionHandler) =>
            _settingsFuture.OnComplete(
                onError: error => completionHandler?.Invoke(XsollaLoginPasswordError.Message(error)),
                onSuccess: configuration => ResendConfirmationLink(configuration, username, completionHandler)
            );

        /// <summary>
        /// Sends the account confirmation email again, using the specified configuration.
        /// </summary>
        /// <remarks>Same as <see cref="ResendConfirmationLink(string, Action{XsollaLoginPasswordError})"/>.</remarks>
        /// <param name="configuration">The client configuration.</param>
        /// <param name="username">Username or email address.</param>
        /// <param name="completionHandler">Callback invoked with <c>null</c> on success, or the error.</param>
        public void ResendConfirmationLink(
            XsollaClientConfiguration configuration, string username,
            Action<XsollaLoginPasswordError> completionHandler
        )
        {
            XsollaLogger.Apply(configuration);

            _loginImpl.ResendConfirmationLink(configuration, username,
                onSuccess: () => completionHandler?.Invoke(null),
                onError: completionHandler
            );
        }

        /// <summary>
        /// Signs the user out of the saved session using the default configuration.
        /// </summary>
        /// <remarks>
        /// On Android, it signs the user out of the Xsolla Login widget session and the email and password session, and
        /// revokes their refresh tokens.
        /// A device ID or social session is kept: the native SDK cannot sign those out, and a device ID sign-in
        /// returns the same user anyway.
        /// On Win/Mac/WebGL, it discards the saved session and revokes its refresh token. A device ID session is kept:
        /// the store's purchases run on it, and a device ID sign-in returns the same user anyway.
        /// On both, a failed server revoke only logs a warning, and the user stays signed out.
        /// A store initialized with the session's access token keeps that token until you deinitialize the store
        /// or pass the next user's token to <c>UpdateAccessToken</c>.
        /// </remarks>
        /// <param name="completionHandler">Callback invoked when complete or on error.</param>
        public void ClearToken(Action<XsollaLoginClientError> completionHandler) =>
            _settingsFuture.OnComplete(
                onError: err => completionHandler?.Invoke(XsollaLoginClientError.Message(err)),
                onSuccess: conf => ClearToken(conf, completionHandler)
            );

        /// <summary>
        /// Signs the user out of the saved session using the specified configuration.
        /// </summary>
        /// <remarks>
        /// Same as <see cref="ClearToken(Action{XsollaLoginClientError})"/>, which says what each platform signs out of and which sessions it keeps.
        /// </remarks>
        /// <param name="configuration">The client configuration.</param>
        /// <param name="completionHandler">Callback invoked when complete or on error.</param>
        public void ClearToken(
            XsollaClientConfiguration configuration,
            Action<XsollaLoginClientError> completionHandler
        ) => _loginImpl.ClearToken(configuration,
                onSuccess: () => completionHandler?.Invoke(null),
                onError: error => completionHandler?.Invoke(XsollaLoginClientError.Message(error))
            );

        /// <summary>
        /// Refreshes the authentication token using the configuration's access token.
        /// </summary>
        /// <param name="completionHandler">Callback with new token or error.</param>
        public void RefreshToken(Action<XsollaLoginToken, XsollaLoginClientError> completionHandler) =>
            _settingsFuture.OnComplete(
                onError: err => completionHandler?.Invoke(null, XsollaLoginClientError.Message(err)),
                onSuccess: conf =>
                    RefreshToken(
                        configuration: conf,
                        token: new XsollaLoginToken(conf.accessToken, refreshToken: "", expirationDate: 0),
                        completionHandler
                    )
            );

        /// <summary>
        /// Refreshes the authentication token using the specified token.
        /// </summary>
        /// <param name="token">Existing token to refresh.</param>
        /// <param name="completionHandler">Callback with new token or error.</param>
        public void RefreshToken(
            XsollaLoginToken token,
            Action<XsollaLoginToken, XsollaLoginClientError> completionHandler
        ) => _settingsFuture.OnComplete(
                onError: err => completionHandler?.Invoke(null, XsollaLoginClientError.Message(err)),
                onSuccess: conf => RefreshToken(conf, token, completionHandler)
            );

        /// <summary>
        /// Refreshes the authentication token using a specific configuration and token.
        /// </summary>
        /// <param name="configuration">Client configuration to use.</param>
        /// <param name="token">Token to refresh.</param>
        /// <param name="completionHandler">Callback with new token or error.</param>
        public void RefreshToken(
            XsollaClientConfiguration configuration,
            XsollaLoginToken token,
            Action<XsollaLoginToken, XsollaLoginClientError> completionHandler
        ) => _loginImpl.RefreshToken(configuration, token,
                onSuccess: token => completionHandler?.Invoke(token, null),
                onError: error => completionHandler?.Invoke(null, XsollaLoginClientError.Message(error))
            );
    }
}
