//
//  StoreKitWrapper.h
//  XsollaMobileSDK
//
//  Created by Vsevolod Klementjev on 12/02/2024.
//  Copyright © 2024 Apple. All rights reserved.
//

#ifndef StoreKitWrapper_h
#define StoreKitWrapper_h

#import <XsollaMobileSDK/XsollaMobileSDK-Swift.h>
// The public Swift package (the default) keeps sign-in (XMLoginManager) in XsollaMobileSDK. The local framework set
// some add-on packages bring moves it to XsollaLoginSDK; bridges that only import this header reach it either way,
// e.g. the Web Shop's openWebViewWithUrl:settings:completion: category.
#if __has_include(<XsollaLoginSDK/XsollaLoginSDK-Swift.h>)
#import <XsollaLoginSDK/XsollaLoginSDK-Swift.h>
#endif

typedef SKXMutablePayment SKMutablePayment;
typedef SKXPayment SKPayment;
typedef SKXPaymentQueue SKPaymentQueue;
typedef SKXPaymentTransaction SKPaymentTransaction;
typedef SKXProduct SKProduct;
typedef SKXProductsRequest SKProductsRequest;
typedef SKXProductsResponse SKProductsResponse;
typedef SKXRequest SKRequest;

#define SKRequestDelegate SKXRequestDelegate
#define SKProductsRequestDelegate SKXProductsRequestDelegate
#define SKPaymentTransactionObserver SKXPaymentTransactionObserver

#endif /* StoreKitWrapper_h */
