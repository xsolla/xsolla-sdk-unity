//
//  XsollaLoginNativeIOS.mm
//  Unity bridge to sign-in: Xsolla Login widget and social sign-in.
//
//  Builds against either iOS framework set. The public Swift package (the default) has XMLoginManager in
//  XsollaMobileSDK and takes SKPaymentSettings. The local set some add-on packages bring has it in
//  XsollaLoginSDK and takes XMLoginSettings, which adds the keychain access group and the ID token.
//

#import <Foundation/Foundation.h>
#import <XsollaMobileSDK/XsollaMobileSDK-Swift.h>
#if __has_include(<XsollaLoginSDK/XsollaLoginSDK-Swift.h>)
#import <XsollaLoginSDK/XsollaLoginSDK-Swift.h>
#define XSOLLA_LOGIN_SDK 1
typedef XMLoginSettings XsollaBridgeLoginSettings;
#else
#define XSOLLA_LOGIN_SDK 0
typedef SKPaymentSettings XsollaBridgeLoginSettings;
#endif

typedef void (*XsollaUnityBridgeJsonCallbackDelegate)(int64_t callbackData, const char *jsonResult, const char *error);

// XsollaStoreClientNativeIOS.mm (the core package's bridge). Declared here rather than in a shared header: the
// packages end up in different folders of the Xcode project.
SKLogLevel XsollaParseLogLevelFromCString(const char* jsonCStr);
void XsollaUnityLogWithOverride(SKLogLevel currentLevel, SKLogLevel level, NSString *format, ...);
SKPaymentSettings* _JsonToPaymentSettingsWithLogLevel(const char* jsonCStr, SKLogLevel currentLogLevel);

#if XSOLLA_LOGIN_SDK
// Login settings: the Login project, OAuth client and presentation come from the payment settings.
static XsollaBridgeLoginSettings* _JsonToLoginSettingsWithLogLevel(const char* jsonCStr, SKLogLevel currentLogLevel) {
    SKPaymentSettings* paymentSettings = _JsonToPaymentSettingsWithLogLevel(jsonCStr, currentLogLevel);
    if (paymentSettings == nil) {
        return nil;
    }
    return [[XMLoginSettings alloc] initWithPaymentSettings:paymentSettings];
}

// Exported for other native bridges, which add their own settings on top.
XMLoginSettings* _JsonToLoginSettings(const char* jsonCStr) {
    return _JsonToLoginSettingsWithLogLevel(jsonCStr, XsollaParseLogLevelFromCString(jsonCStr));
}
#else
// The public package signs in with the payment settings themselves.
static XsollaBridgeLoginSettings* _JsonToLoginSettingsWithLogLevel(const char* jsonCStr, SKLogLevel currentLogLevel) {
    return _JsonToPaymentSettingsWithLogLevel(jsonCStr, currentLogLevel);
}
#endif

extern "C"
{
    void _XsollaUnityBridgeLoginWidget(const char* settingsJson, XsollaUnityBridgeJsonCallbackDelegate callback, int64_t callbackData) {
        SKLogLevel logLevel = XsollaParseLogLevelFromCString(settingsJson);
        XsollaUnityLogWithOverride(logLevel, SKLogLevelVerbose, @"_XsollaUnityBridgeLoginWidget %s", settingsJson);
        
        XsollaBridgeLoginSettings* settings = _JsonToLoginSettingsWithLogLevel(settingsJson, logLevel);
        if (settings == nil) {
            callback(callbackData, NULL, "Invalid settings");
            return;
        }
                
        [[XMLoginManager shared] authWithXsollaWidgetWithSettings:settings completion:^(XMAccessTokenInfo * _Nullable token, NSError * _Nullable error) {
            NSString* result = [token toJsonString];
            callback(callbackData, result ? [result UTF8String] : NULL, error ? [error.description UTF8String] : NULL);
        }];
    }

    void _XsollaUnityBridgeLoginWithSocialAccount(const char* settingsJson, const char* providerCStr, const char* accessTokenCStr, XsollaUnityBridgeJsonCallbackDelegate callback, int64_t callbackData) {
        SKLogLevel logLevel = XsollaParseLogLevelFromCString(settingsJson);
        XsollaUnityLogWithOverride(logLevel, SKLogLevelVerbose, @"_XsollaUnityBridgeLoginWithSocialAccount with provider %s and access token %s, %s", providerCStr, accessTokenCStr, settingsJson);
        
        XsollaBridgeLoginSettings* settings = _JsonToLoginSettingsWithLogLevel(settingsJson, logLevel);
        if (settings == nil) {
            callback(callbackData, NULL, "Invalid settings");
            return;
        }
        
        NSString* providerName = providerCStr ? [NSString stringWithUTF8String:providerCStr] : nil;
        NSString* accessToken = accessTokenCStr ? [NSString stringWithUTF8String:accessTokenCStr] : nil;
        
        if (providerName == nil || accessToken == nil) {
            callback(callbackData, NULL, "Invalid provider name / access token");
            return;
        }
        
        XMSocialNetworkProvider provider = XMSocialNetworkProviderXsolla;
        
        if ([providerName isEqualToString:@"xsolla"]) {
            provider = XMSocialNetworkProviderXsolla;
        } else if ([providerName isEqualToString:@"epicgames"]) {
            provider = XMSocialNetworkProviderEpicgames;
        } else {
            XsollaUnityLogWithOverride(logLevel, SKLogLevelWarning, @"_XsollaUnityBridgeLoginWithSocialAccount: unsupported socialProvider name value: %@", providerName);
            callback(callbackData, NULL, "Unsupported social provider");
            return;
        }
        
        [[XMLoginManager shared] authWithSocialProviderWithSettings:settings provider:provider socialAccessToken:accessToken completion:^(XMAccessTokenInfo * _Nullable token, NSError * _Nullable error) {
            NSString* result = [token toJsonString];
            callback(callbackData, result ? [result UTF8String] : NULL, error ? [error.description UTF8String] : NULL);
        }];
    }

    void _XsollaUnityBridgeClearToken(const char* settingsJson, XsollaUnityBridgeJsonCallbackDelegate callback, int64_t callbackData) {
        SKLogLevel logLevel = XsollaParseLogLevelFromCString(settingsJson);
        XsollaUnityLogWithOverride(logLevel, SKLogLevelVerbose, @"_XsollaUnityBridgeClearToken");

        XsollaBridgeLoginSettings* settings = _JsonToLoginSettingsWithLogLevel(settingsJson, logLevel);
        if (settings == nil) {
            callback(callbackData, NULL, "Invalid settings");
            return;
        }

        [[XMLoginManager shared] clearWidgetAuthTokenWithSettings:settings];
        callback(callbackData, "{}", NULL);
    }

    void _XsollaUnityBridgeRefreshToken(const char* settingsJson, const char* tokenCStr, const char* refreshTokenCStr, int expirationTime, XsollaUnityBridgeJsonCallbackDelegate callback, int64_t callbackData) {
        SKLogLevel logLevel = XsollaParseLogLevelFromCString(settingsJson);
        XsollaUnityLogWithOverride(logLevel, SKLogLevelVerbose, @"_XsollaUnityBridgeRefreshToken");
        
        XsollaBridgeLoginSettings* settings = _JsonToLoginSettingsWithLogLevel(settingsJson, logLevel);
        if (settings == nil) {
            callback(callbackData, NULL, "Invalid settings");
            return;
        }

        NSString* token = [NSString stringWithUTF8String:tokenCStr];
        NSString* refreshToken = [NSString stringWithUTF8String:refreshTokenCStr];
        NSDate* expiresIn = [NSDate dateWithTimeIntervalSinceNow:expirationTime];

#if XSOLLA_LOGIN_SDK
        XMAccessTokenInfo* tokenInfo = [[XMAccessTokenInfo alloc] initWithAccessToken:token expiresIn:expiresIn refreshToken:refreshToken tokenType:@"bearer" idToken:nil];
#else
        XMAccessTokenInfo* tokenInfo = [[XMAccessTokenInfo alloc] initWithAccessToken:token expiresIn:expiresIn refreshToken:refreshToken tokenType:@"bearer"];
#endif

        [[XMLoginManager shared] refreshWidgetAuthToken:tokenInfo settings:settings completion:^(XMAccessTokenInfo * _Nullable token, NSError * _Nullable error) {
            NSString* result = [token toJsonString];
            callback(callbackData, result ? [result UTF8String] : NULL, result ? NULL : (error ? [error.description UTF8String] : "failed to parse token"));
        }];
    }

    void _XsollaUnityBridgeLoadWidgetAuthToken(const char* settingsJson, XsollaUnityBridgeJsonCallbackDelegate callback, int64_t callbackData) {
        SKLogLevel logLevel = XsollaParseLogLevelFromCString(settingsJson);
        XsollaUnityLogWithOverride(logLevel, SKLogLevelVerbose, @"_XsollaUnityBridgeLoadWidgetAuthToken");

        XsollaBridgeLoginSettings* settings = _JsonToLoginSettingsWithLogLevel(settingsJson, logLevel);
        if (settings == nil) {
            callback(callbackData, NULL, "Invalid settings");
            return;
        }

        [[XMLoginManager shared] loadWidgetAuthTokenWithSettings:settings completion:^(XMAccessTokenInfo * _Nullable token, NSError * _Nullable error) {
            NSString* result = [token toJsonString];
            callback(callbackData, result ? [result UTF8String] : NULL, result ? NULL : (error ? [error.description UTF8String] : "failed to parse token"));
        }];
    }
}
