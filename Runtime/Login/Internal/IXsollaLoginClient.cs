using System;
using Xsolla.SDK.Common;

namespace Xsolla.SDK.Login
{
    internal interface IXsollaLoginClient
    {
        void Login(XsollaClientConfiguration configuration, LoginResultFunc onSuccess, ErrorFunc onError);
        void LoginSilently(XsollaClientConfiguration configuration, LoginResultFunc onSuccess, ErrorFunc onError);
        void LoginWithSocialAccount(XsollaClientConfiguration configuration, string provider, string accountToken, LoginResultFunc onSuccess, ErrorFunc onError);

        void LoginWithPassword(XsollaClientConfiguration configuration, string username, string password, LoginResultFunc onSuccess, Action<XsollaLoginPasswordError> onError);
        void Register(XsollaClientConfiguration configuration, string username, string password, string email, XsollaLoginClientRegisterArgs args, Action onSuccess, Action<XsollaLoginPasswordError> onError);
        void ResetPassword(XsollaClientConfiguration configuration, string email, Action onSuccess, Action<XsollaLoginPasswordError> onError);
        void ResendConfirmationLink(XsollaClientConfiguration configuration, string username, Action onSuccess, Action<XsollaLoginPasswordError> onError);

        void ClearToken(XsollaClientConfiguration configuration, ClearTokenResultFunc onSuccess, ErrorFunc onError);
        void RefreshToken(XsollaClientConfiguration configuration, XsollaLoginToken token, LoginResultFunc onSuccess, ErrorFunc onError);

    }
}