using System;
using JetBrains.Annotations;
using Xsolla.SDK.Common;
using Xsolla.SDK.Utils;

namespace Xsolla.SDK.Login
{
    /// <summary>
    /// Represents an error returned by the Xsolla Login Client.
    /// </summary>
    [Serializable]
    public class XsollaLoginClientError
    {
        /// <summary>
        /// The error message.
        /// </summary>
        public string message;

        /// <summary>
        /// Constructs an error with the provided message.
        /// </summary>
        /// <param name="message">The error message.</param>
        public XsollaLoginClientError(string message)
        {
            this.message = message;
        }

        /// <summary>
        /// Static factory method to create an error instance with a given message.
        /// </summary>
        /// <param name="message">The error message.</param>
        /// <returns>A new instance of <see cref="XsollaLoginClientError"/>.</returns>
        public static XsollaLoginClientError Message(string message) => new XsollaLoginClientError(message);

        /// <summary>
        /// Returns the error message as a string.
        /// </summary>
        /// <returns>The error message.</returns>
        public override string ToString() => message;
    }

    /// <summary>
    /// Why an email and password Xsolla Login call failed, for the cases an app can act on.
    /// </summary>
    public enum XsollaLoginPasswordErrorReason
    {
        /// <summary>
        /// Any other failure, such as a network failure, a configuration without an OAuth 2.0 client ID, or a platform
        /// without email and password Xsolla Login. The error message tells more.
        /// </summary>
        Other = 0,

        /// <summary>
        /// No account has the username or email given, or its password is another one; Login API error <c>003-001</c>.
        /// The server does not tell which of the two is wrong.
        /// </summary>
        WrongUsernameOrPassword = 1,

        /// <summary>
        /// The account exists but its email was never confirmed; Login API error <c>003-007</c>. The user confirms it
        /// through the link from the email, which <see cref="XsollaLoginClient.ResendConfirmationLink(string, Action{XsollaLoginPasswordError})"/>
        /// sends again.
        /// </summary>
        AccountNotConfirmed = 2,

        /// <summary>
        /// The server wants a captcha solved before it checks the password, usually after several failed attempts;
        /// Login API error <c>010-007</c>. The SDK cannot solve a captcha, so ask the user to try again later.
        /// </summary>
        CaptchaRequired = 3,

        /// <summary>
        /// The Login project has email and password authentication turned off in Publisher Account; Login API error
        /// <c>003-021</c>. Not something the user can fix.
        /// </summary>
        AuthenticationDisabled = 4,

        /// <summary>
        /// The account is banned; Login API error <c>002-040</c>. Trying again does not help.
        /// </summary>
        AccountBanned = 5,
    }

    /// <summary>
    /// Represents an error returned by an email and password call of the Xsolla Login Client, with the reason an app
    /// can act on.
    /// </summary>
    [Serializable]
    public class XsollaLoginPasswordError : XsollaLoginClientError
    {
        /// <summary>
        /// Why the call failed.
        /// </summary>
        public XsollaLoginPasswordErrorReason reason;

        /// <summary>
        /// Constructs an error with the provided reason and message.
        /// </summary>
        /// <param name="reason">Why the call failed.</param>
        /// <param name="message">The error message.</param>
        public XsollaLoginPasswordError(XsollaLoginPasswordErrorReason reason, string message) : base(message)
        {
            this.reason = reason;
        }

        /// <summary>
        /// Static factory method to create an error instance with a given message and the
        /// <see cref="XsollaLoginPasswordErrorReason.Other"/> reason.
        /// </summary>
        /// <param name="message">The error message.</param>
        /// <returns>A new instance of <see cref="XsollaLoginPasswordError"/>.</returns>
        public new static XsollaLoginPasswordError Message(string message) =>
            new XsollaLoginPasswordError(XsollaLoginPasswordErrorReason.Other, message);

        /// <summary>
        /// Creates an error from the code of a Login API error response, such as <c>003-001</c>.
        /// </summary>
        /// <remarks>
        /// One mapping serves all four email and password endpoints, although each answers only some of the codes.
        /// An unknown, empty or <c>null</c> code is <see cref="XsollaLoginPasswordErrorReason.Other"/>.
        /// </remarks>
        /// <param name="code">The <c>error.code</c> of the response, or <c>null</c> when there was none.</param>
        /// <param name="message">The error message.</param>
        /// <returns>A new instance of <see cref="XsollaLoginPasswordError"/>.</returns>
        internal static XsollaLoginPasswordError FromLoginApiErrorCode(string code, string message)
        {
            XsollaLoginPasswordErrorReason reason;
            switch (code)
            {
                case "003-001": reason = XsollaLoginPasswordErrorReason.WrongUsernameOrPassword; break;
                case "003-007": reason = XsollaLoginPasswordErrorReason.AccountNotConfirmed; break;
                case "010-007": reason = XsollaLoginPasswordErrorReason.CaptchaRequired; break;
                case "003-021": reason = XsollaLoginPasswordErrorReason.AuthenticationDisabled; break;
                case "002-040": reason = XsollaLoginPasswordErrorReason.AccountBanned; break;
                default: reason = XsollaLoginPasswordErrorReason.Other; break;
            }

            return new XsollaLoginPasswordError(reason, message);
        }
    }

    /// <summary>
    /// Holds the token information for the logged-in user.
    /// </summary>
    [Serializable]
    public class XsollaLoginToken
    {
        /// <summary>
        /// The access token string.
        /// </summary>
        public string accessToken;

        /// <summary>
        /// The refresh token string.
        /// </summary>
        public string refreshToken;

        /// <summary>
        /// Expiration date of the access token, represented as a Unix timestamp (seconds).
        /// </summary>
        public long expirationDate;

        /// <summary>
        /// Gets an empty instance of <see cref="XsollaLoginToken"/>.
        /// </summary>
        public static XsollaLoginToken Empty => new XsollaLoginToken("", "", 0);

        /// <summary>
        /// Default constructor for serialization.
        /// </summary>
        public XsollaLoginToken() { }

        /// <summary>
        /// Constructs a token instance with access token, refresh token, and expiration.
        /// </summary>
        /// <param name="accessToken">Access token string.</param>
        /// <param name="refreshToken">Refresh token string.</param>
        /// <param name="expirationDate">Unix timestamp of expiration.</param>
        public XsollaLoginToken(string accessToken, string refreshToken, long expirationDate)
        {
            this.accessToken = accessToken;
            this.refreshToken = refreshToken;
            this.expirationDate = expirationDate;
        }

        /// <summary>
        /// Constructs a token instance with access token.
        /// </summary>
        /// <param name="accessToken">Access token string.</param>
        public XsollaLoginToken(string accessToken) : this(
            accessToken, refreshToken: string.Empty, expirationDate: 0
        ) {}

        /// <summary>
        /// Returns a string representation of the token.
        /// </summary>
        /// <returns>A formatted string with token data.</returns>
        /// <remarks>
        /// With secret obfuscation on, it obfuscates both tokens.
        /// </remarks>
        public override string ToString() =>
            $"XsollaLoginToken: AccessToken={LogObfuscation.ObfuscateIfEnabled(accessToken)}, " +
            $"RefreshToken={LogObfuscation.ObfuscateIfEnabled(refreshToken)}, ExpirationDate={expirationDate}";

        /// <summary>
        /// Gets the number of seconds remaining before the token expires.
        /// Returns 0 if expiration date is not set.
        /// </summary>
        public long expiresIn => expirationDate > 0
            ? expirationDate - DateTimeOffset.UtcNow.ToUnixTimeSeconds()
            : 0;
    }

    /// <summary>
    /// Provides access to Xsolla Login-specific settings using the common settings asset.
    /// </summary>
    public class XsollaLoginClientSettingsAsset : XsollaClientSettingsAsset
    {
        /// <summary>
        /// Gets an instance of the client settings asset.
        /// </summary>
        public new static XsollaClientSettingsAsset Instance() => XsollaClientSettingsAsset.Instance();
    }

    /// <summary>
    /// Extends base client settings with login-specific builders.
    /// </summary>
    [Serializable]
    public class XsollaLoginClientSettings : XsollaClientSettings
    {
        /// <summary>
        /// Builder class for constructing <see cref="XsollaLoginClientSettings"/>.
        /// </summary>
        public new class Builder : XsollaClientSettings.Builder
        {
            /// <summary>
            /// Creates a new builder instance.
            /// </summary>
            public new static Builder Create() => new Builder();

            /// <summary>
            /// Updates the builder with an existing settings instance.
            /// </summary>
            /// <param name="settings">Settings to apply to the builder.</param>
            /// <returns>The updated builder instance.</returns>
            public new static Builder Update(XsollaClientSettings settings)
            {
                var builder = new Builder();
                builder._settings = settings;
                return builder;
            }
        }
    }

    /// <summary>
    /// Extends base client configuration with login-specific builders.
    /// </summary>
    [Serializable]
    public class XsollaLoginClientConfiguration : XsollaClientConfiguration
    {
        /// <summary>
        /// Builder class for constructing <see cref="XsollaLoginClientConfiguration"/>.
        /// </summary>
        public new class Builder : XsollaClientConfiguration.Builder
        {
            /// <summary>
            /// Creates a new builder instance.
            /// </summary>
            public new static Builder Create() => new Builder();

            /// <summary>
            /// Updates the builder with an existing configuration instance.
            /// </summary>
            /// <param name="configuration">Configuration to apply.</param>
            /// <returns>The updated builder instance.</returns>
            public new static Builder Update(XsollaClientConfiguration configuration)
            {
                var builder = new Builder();
                builder._configuration = configuration;
                return builder;
            }
        }
    }

    /// <summary>
    /// Contains the URL that triggers WebView dismissal in the login flow.
    /// </summary>
    [Serializable]
    public class XsollaLoginClientWebViewDismissUrl
    {
        /// <summary>
        /// The URL used to close the WebView.
        /// </summary>
        public string url;
    }

    /// <summary>
    /// Contains authentication token details returned by the login process.
    /// </summary>
    [Serializable]
    public class XsollaLoginClientTokenInfo
    {
        /// <summary>
        /// The access token string.
        /// </summary>
        public string accessToken;

        /// <summary>
        /// The refresh token string.
        /// </summary>
        public string refreshToken;

        /// <summary>
        /// The number of seconds until the token expires.
        /// </summary>
        public int expiresIn;
    }

    /// <summary>
    /// Optional arguments for <see cref="XsollaLoginClient.Register(string, string, string, XsollaLoginClientRegisterArgs, Action{XsollaLoginPasswordError})"/>.
    /// </summary>
    public class XsollaLoginClientRegisterArgs
    {
        /// <summary>
        /// Whether the user consented to the processing of their personal data (optional). Login projects that ask
        /// for this consent reject a registration without it. Not sent when <c>null</c>.
        /// </summary>
        public bool? acceptConsent = null;

        /// <summary>
        /// Whether the user agreed to receive the newsletter (optional). <c>null</c> is sent as not agreed.
        /// </summary>
        public bool? promoEmailAgreement = null;

        /// <summary>
        /// URI to redirect the user to after account confirmation (optional). Must be identical to an OAuth 2.0
        /// redirect URI specified in Publisher Account. <c>null</c> uses the SDK default.
        /// </summary>
        [CanBeNull] public string redirectUri = null;

        /// <summary>
        /// Gets an empty registration arguments instance.
        /// </summary>
        public static XsollaLoginClientRegisterArgs Empty => Builder.Create().Build();

        public class Builder
        {
            private XsollaLoginClientRegisterArgs _args = new XsollaLoginClientRegisterArgs();

            /// <summary>
            /// Creates a new builder instance.
            /// </summary>
            public static Builder Create() => new Builder();

            public Builder SetAcceptConsent(bool? acceptConsent)  { _args.acceptConsent = acceptConsent; return this; }
            public Builder SetPromoEmailAgreement(bool? promoEmailAgreement)  { _args.promoEmailAgreement = promoEmailAgreement; return this; }
            public Builder SetRedirectUri([CanBeNull] string redirectUri)  { _args.redirectUri = redirectUri; return this; }

            public XsollaLoginClientRegisterArgs Build() => _args;
        }
    }
}
