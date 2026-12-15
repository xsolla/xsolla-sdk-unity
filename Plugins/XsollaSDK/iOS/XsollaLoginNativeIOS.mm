//
//  XsollaLoginNativeIOS.mm
//  Unity bridge to Xsolla Login sign-in: the Login widget, social, and email and password.
//
//  XMLoginManager is in XsollaMobileSDK and takes SKPaymentSettings, in the public Swift package and in the local
//  framework set some add-on packages bring. The email and password calls are looked up at run time: frameworks
//  without them answer an error instead of failing to link.
//

#import <Foundation/Foundation.h>
#import <objc/message.h>
#import <XsollaMobileSDK/XsollaMobileSDK-Swift.h>

typedef void (*XsollaUnityBridgeJsonCallbackDelegate)(int64_t callbackData, const char *jsonResult, const char *error);

// XsollaStoreClientNativeIOS.mm (the core package's bridge). Declared here rather than in a shared header: the
// packages end up in different folders of the Xcode project.
NSDictionary* XsollaJsonDictionaryFromCString(const char* jsonCStr);
SKLogLevel XsollaParseLogLevelFromCString(const char* jsonCStr);
void XsollaUnityLogWithOverride(SKLogLevel currentLevel, SKLogLevel level, NSString *format, ...);
SKPaymentSettings* _JsonToPaymentSettingsWithLogLevel(const char* jsonCStr, SKLogLevel currentLogLevel);

static SKPaymentSettings* _JsonToLoginSettingsWithLogLevel(const char* jsonCStr, SKLogLevel currentLogLevel) {
    return _JsonToPaymentSettingsWithLogLevel(jsonCStr, currentLogLevel);
}

typedef void (^XsollaBridgeTokenCompletion)(XMAccessTokenInfo* _Nullable token, NSError* _Nullable error);
typedef void (^XsollaBridgeErrorCompletion)(NSError* _Nullable error);

// Domain of the native XMLoginPasswordError, whose code is the reason.
static NSString* const kXsollaLoginPasswordErrorDomain = @"com.xsolla.login.password.error";

static const char* kXsollaPasswordLoginUnavailable = "{\"message\":\"Email and password Xsolla Login needs a newer Xsolla Mobile SDK for iOS\",\"reason\":\"Other\"}";

// The error JSON the C# XsollaLoginClientHelpers.JsonToPasswordError reads: the message, and the reason by the name of
// the C# XsollaLoginPasswordErrorReason value.
static NSString* XsollaPasswordErrorJson(NSError* error) {
    NSString* reason = @"Other";
    if ([error.domain isEqualToString:kXsollaLoginPasswordErrorDomain]) {
        switch (error.code) {
            case 1: reason = @"WrongUsernameOrPassword"; break;
            case 2: reason = @"AccountNotConfirmed"; break;
            case 3: reason = @"CaptchaRequired"; break;
            case 4: reason = @"AuthenticationDisabled"; break;
            case 5: reason = @"AccountBanned"; break;
            default: break;
        }
    }
    NSString* message = error.localizedDescription ?: @"Unknown error";
    NSData* data = [NSJSONSerialization dataWithJSONObject:@{ @"message": message, @"reason": reason } options:0 error:nil];
    return data ? [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding] : @"{\"message\":\"Unknown error\",\"reason\":\"Other\"}";
}

static NSString* XsollaStringOrEmpty(const char* cStr) {
    return cStr ? [NSString stringWithUTF8String:cStr] : @"";
}

// The password call of the native SDK, or NULL if the linked framework has none.
static SEL XsollaPasswordSelector(NSString* name) {
    SEL selector = NSSelectorFromString(name);
    return [[XMLoginManager shared] respondsToSelector:selector] ? selector : NULL;
}

static void XsollaCompletePasswordError(XsollaUnityBridgeJsonCallbackDelegate callback, int64_t callbackData, NSError* error) {
    callback(callbackData, NULL, [XsollaPasswordErrorJson(error) UTF8String]);
}

extern "C"
{
    void _XsollaUnityBridgeLoginWidget(const char* settingsJson, XsollaUnityBridgeJsonCallbackDelegate callback, int64_t callbackData) {
        SKLogLevel logLevel = XsollaParseLogLevelFromCString(settingsJson);
        XsollaUnityLogWithOverride(logLevel, SKLogLevelVerbose, @"_XsollaUnityBridgeLoginWidget %s", settingsJson);
        
        SKPaymentSettings* settings = _JsonToLoginSettingsWithLogLevel(settingsJson, logLevel);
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
        
        SKPaymentSettings* settings = _JsonToLoginSettingsWithLogLevel(settingsJson, logLevel);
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

        SKPaymentSettings* settings = _JsonToLoginSettingsWithLogLevel(settingsJson, logLevel);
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
        
        SKPaymentSettings* settings = _JsonToLoginSettingsWithLogLevel(settingsJson, logLevel);
        if (settings == nil) {
            callback(callbackData, NULL, "Invalid settings");
            return;
        }

        NSString* token = [NSString stringWithUTF8String:tokenCStr];
        NSString* refreshToken = [NSString stringWithUTF8String:refreshTokenCStr];
        NSDate* expiresIn = [NSDate dateWithTimeIntervalSinceNow:expirationTime];

        XMAccessTokenInfo* tokenInfo = [[XMAccessTokenInfo alloc] initWithAccessToken:token expiresIn:expiresIn refreshToken:refreshToken tokenType:@"bearer"];

        [[XMLoginManager shared] refreshWidgetAuthToken:tokenInfo settings:settings completion:^(XMAccessTokenInfo * _Nullable token, NSError * _Nullable error) {
            NSString* result = [token toJsonString];
            callback(callbackData, result ? [result UTF8String] : NULL, result ? NULL : (error ? [error.description UTF8String] : "failed to parse token"));
        }];
    }

    void _XsollaUnityBridgeLoadWidgetAuthToken(const char* settingsJson, XsollaUnityBridgeJsonCallbackDelegate callback, int64_t callbackData) {
        SKLogLevel logLevel = XsollaParseLogLevelFromCString(settingsJson);
        XsollaUnityLogWithOverride(logLevel, SKLogLevelVerbose, @"_XsollaUnityBridgeLoadWidgetAuthToken");

        SKPaymentSettings* settings = _JsonToLoginSettingsWithLogLevel(settingsJson, logLevel);
        if (settings == nil) {
            callback(callbackData, NULL, "Invalid settings");
            return;
        }

        [[XMLoginManager shared] loadWidgetAuthTokenWithSettings:settings completion:^(XMAccessTokenInfo * _Nullable token, NSError * _Nullable error) {
            NSString* result = [token toJsonString];
            callback(callbackData, result ? [result UTF8String] : NULL, result ? NULL : (error ? [error.description UTF8String] : "failed to parse token"));
        }];
    }

    // MARK: - Email and password

    void _XsollaUnityBridgeLoginWithPassword(const char* settingsJson, const char* usernameCStr, const char* passwordCStr, XsollaUnityBridgeJsonCallbackDelegate callback, int64_t callbackData) {
        SKLogLevel logLevel = XsollaParseLogLevelFromCString(settingsJson);
        XsollaUnityLogWithOverride(logLevel, SKLogLevelVerbose, @"_XsollaUnityBridgeLoginWithPassword");

        SEL selector = XsollaPasswordSelector(@"authWithPasswordWithSettings:username:password:completion:");
        if (selector == NULL) {
            callback(callbackData, NULL, kXsollaPasswordLoginUnavailable);
            return;
        }
        SKPaymentSettings* settings = _JsonToLoginSettingsWithLogLevel(settingsJson, logLevel);
        if (settings == nil) {
            callback(callbackData, NULL, "Invalid settings");
            return;
        }

        XsollaBridgeTokenCompletion completion = ^(XMAccessTokenInfo* _Nullable token, NSError* _Nullable error) {
            NSString* result = [token toJsonString];
            if (result) {
                callback(callbackData, [result UTF8String], NULL);
            } else {
                XsollaCompletePasswordError(callback, callbackData, error ?: [NSError errorWithDomain:kXsollaLoginPasswordErrorDomain code:0 userInfo:@{ NSLocalizedDescriptionKey: @"failed to parse token" }]);
            }
        };
        ((void (*)(id, SEL, SKPaymentSettings*, NSString*, NSString*, XsollaBridgeTokenCompletion))objc_msgSend)(
            [XMLoginManager shared], selector, settings, XsollaStringOrEmpty(usernameCStr), XsollaStringOrEmpty(passwordCStr), completion);
    }

    // argsJson: the C# XsollaLoginClientRegisterArgs, {"acceptConsent": bool, "promoEmailAgreement": bool,
    // "redirectUri": string}, each left out when not set.
    void _XsollaUnityBridgeRegister(const char* settingsJson, const char* usernameCStr, const char* passwordCStr, const char* emailCStr, const char* argsJson, XsollaUnityBridgeJsonCallbackDelegate callback, int64_t callbackData) {
        SKLogLevel logLevel = XsollaParseLogLevelFromCString(settingsJson);
        XsollaUnityLogWithOverride(logLevel, SKLogLevelVerbose, @"_XsollaUnityBridgeRegister");

        SEL selector = XsollaPasswordSelector(@"registerWithSettings:username:password:email:options:completion:");
        Class optionsClass = NSClassFromString(@"XMLoginRegistrationOptions");
        if (selector == NULL || optionsClass == Nil) {
            callback(callbackData, NULL, kXsollaPasswordLoginUnavailable);
            return;
        }
        SKPaymentSettings* settings = _JsonToLoginSettingsWithLogLevel(settingsJson, logLevel);
        if (settings == nil) {
            callback(callbackData, NULL, "Invalid settings");
            return;
        }

        id options = [[optionsClass alloc] init];
        NSDictionary* args = argsJson ? XsollaJsonDictionaryFromCString(argsJson) : nil;
        id acceptConsent = args[@"acceptConsent"];
        if ([acceptConsent isKindOfClass:[NSNumber class]]) {
            [options setValue:acceptConsent forKey:@"acceptConsent"];
        }
        id promoEmailAgreement = args[@"promoEmailAgreement"];
        if ([promoEmailAgreement isKindOfClass:[NSNumber class]]) {
            [options setValue:promoEmailAgreement forKey:@"promoEmailAgreement"];
        }
        id redirectUri = args[@"redirectUri"];
        if ([redirectUri isKindOfClass:[NSString class]] && [redirectUri length] > 0) {
            [options setValue:redirectUri forKey:@"redirectUrl"];
        }

        // A token comes back when the Login project signs new users in right away; the SDK caches it, so
        // LoginSilently restores that session.
        XsollaBridgeTokenCompletion completion = ^(XMAccessTokenInfo* _Nullable token, NSError* _Nullable error) {
            if (error) {
                XsollaCompletePasswordError(callback, callbackData, error);
            } else {
                callback(callbackData, "{}", NULL);
            }
        };
        ((void (*)(id, SEL, SKPaymentSettings*, NSString*, NSString*, NSString*, id, XsollaBridgeTokenCompletion))objc_msgSend)(
            [XMLoginManager shared], selector, settings, XsollaStringOrEmpty(usernameCStr), XsollaStringOrEmpty(passwordCStr), XsollaStringOrEmpty(emailCStr), options, completion);
    }

    void _XsollaUnityBridgeResetPassword(const char* settingsJson, const char* usernameCStr, XsollaUnityBridgeJsonCallbackDelegate callback, int64_t callbackData) {
        SKLogLevel logLevel = XsollaParseLogLevelFromCString(settingsJson);
        XsollaUnityLogWithOverride(logLevel, SKLogLevelVerbose, @"_XsollaUnityBridgeResetPassword");

        SEL selector = XsollaPasswordSelector(@"resetPasswordWithSettings:username:redirectUrl:completion:");
        if (selector == NULL) {
            callback(callbackData, NULL, kXsollaPasswordLoginUnavailable);
            return;
        }
        SKPaymentSettings* settings = _JsonToLoginSettingsWithLogLevel(settingsJson, logLevel);
        if (settings == nil) {
            callback(callbackData, NULL, "Invalid settings");
            return;
        }

        XsollaBridgeErrorCompletion completion = ^(NSError* _Nullable error) {
            if (error) {
                XsollaCompletePasswordError(callback, callbackData, error);
            } else {
                callback(callbackData, "{}", NULL);
            }
        };
        ((void (*)(id, SEL, SKPaymentSettings*, NSString*, NSString*, XsollaBridgeErrorCompletion))objc_msgSend)(
            [XMLoginManager shared], selector, settings, XsollaStringOrEmpty(usernameCStr), nil, completion);
    }

    void _XsollaUnityBridgeResendConfirmationLink(const char* settingsJson, const char* usernameCStr, XsollaUnityBridgeJsonCallbackDelegate callback, int64_t callbackData) {
        SKLogLevel logLevel = XsollaParseLogLevelFromCString(settingsJson);
        XsollaUnityLogWithOverride(logLevel, SKLogLevelVerbose, @"_XsollaUnityBridgeResendConfirmationLink");

        SEL selector = XsollaPasswordSelector(@"resendConfirmationLinkWithSettings:username:redirectUrl:completion:");
        if (selector == NULL) {
            callback(callbackData, NULL, kXsollaPasswordLoginUnavailable);
            return;
        }
        SKPaymentSettings* settings = _JsonToLoginSettingsWithLogLevel(settingsJson, logLevel);
        if (settings == nil) {
            callback(callbackData, NULL, "Invalid settings");
            return;
        }

        XsollaBridgeErrorCompletion completion = ^(NSError* _Nullable error) {
            if (error) {
                XsollaCompletePasswordError(callback, callbackData, error);
            } else {
                callback(callbackData, "{}", NULL);
            }
        };
        ((void (*)(id, SEL, SKPaymentSettings*, NSString*, NSString*, XsollaBridgeErrorCompletion))objc_msgSend)(
            [XMLoginManager shared], selector, settings, XsollaStringOrEmpty(usernameCStr), nil, completion);
    }
}
