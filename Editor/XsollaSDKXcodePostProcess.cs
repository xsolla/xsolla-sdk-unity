#if UNITY_IOS
using UnityEditor.Callbacks;
using UnityEditor;
using UnityEditor.iOS.Xcode;
using UnityEditor.iOS.Xcode.Extensions;

using System.Collections.Generic;
using System.IO;
using System.Linq;
using UnityEngine;

namespace Xsolla.SDK.Editor
{
    /// <summary>
    /// Puts the native iOS SDK into the Xcode project, in one of two ways:
    /// <list type="bullet">
    /// <item><b>Swift package</b>, the default: <c>XsollaMobileSDK</c> from <see cref="PackageUrl"/> at <see cref="PackageVersion"/>.
    /// The core package always ships this way.</item>
    /// <item><b>Local frameworks</b>: when an installed package carries <c>XsollaMobileSDK.xcframework</c> in a
    /// <c>Plugins/.../iOS/libs~</c> folder (an add-on package built on an iOS SDK build the Swift package doesn't
    /// have yet), every Xsolla framework is embedded from those copies instead. They are
    /// built against each other's exact builds, so they ship as one set and never mix with the Swift package.</item>
    /// </list>
    /// <c>libs~</c> is a folder Unity does not import, so the plugin importer never adds a second copy. Each XCFramework
    /// has device and simulator slices, so device and simulator builds both link.
    /// </summary>
    public class XsollaSDKXcodePostProcess
    {
        // Scripts/pack-upm.py check reads these: keep them plain string constants.
        const string PackageUrl = "https://github.com/xsolla/xsolla-sdk-ios";
        const string PackageVersion = "3.15.0";
        const string PackageProduct = "XsollaMobileSDK";

        /// <summary>The core of the local set; its presence switches the build to local frameworks.</summary>
        const string LocalCoreProduct = "XsollaMobileSDK";

        /// <summary>The frameworks the core embeds in local mode. Other packages add theirs with <see cref="AddNativeSDK"/>.</summary>
        static readonly string[] LocalCoreProducts = { "XsollaMobileSDK", "XsollaLoginSDK" };

        [PostProcessBuild]
        public static void OnPostProcessBuild(BuildTarget buildTarget, string buildPath)
        {
            if (buildTarget != BuildTarget.iOS) return;

            AddUrlTypes(buildPath);

            string localCore = FindFramework(LocalCoreProduct);
            if (localCore != null)
            {
                Debug.Log($"[Xsolla] iOS: embedding the local framework set from {Path.GetDirectoryName(localCore)}.");
                AddFrameworks(buildPath, LocalCoreProducts);
            }
            else
            {
                Debug.Log($"[Xsolla] iOS: {PackageProduct} from the Swift package {PackageUrl} {PackageVersion}.");
                AddSwiftPackage(buildPath);
            }
        }

        /// <summary>
        /// Embeds a package's own native iOS frameworks, from the local <c>&lt;product&gt;.xcframework</c> copies in its
        /// <c>libs~</c> folder. They exist only in the local set: with the Swift package they are left out, and the
        /// package's native bridge reports its calls as unavailable.
        /// </summary>
        /// <param name="buildPath">The Xcode project folder.</param>
        /// <param name="products">Framework names without extension, as in <c>libs~/&lt;product&gt;.xcframework</c>.</param>
        internal static void AddNativeSDK(string buildPath, params string[] products)
        {
            if (FindFramework(LocalCoreProduct) != null)
            {
                AddFrameworks(buildPath, products);
                return;
            }

            foreach (string product in products)
            {
                string found = FindFramework(product);
                if (found != null)
                    Debug.LogError($"[Xsolla] iOS: {found} is built against the local framework set, but " +
                                   $"{LocalCoreProduct}.xcframework is not installed, so the build uses the Swift package. " +
                                   "Install the package that carries the local set, or remove the framework.");
                else
                    Debug.LogWarning($"[Xsolla] iOS: {product} is not in this build: it ships only with the local framework set, " +
                                     $"and the build uses the Swift package {PackageVersion}. Its calls report that they are unavailable. " +
                                     "A .unitypackage doesn't carry the set; install the package from its .tgz.");
            }
        }

        static void AddUrlTypes(string buildPath)
        {
            string plistInfoPath = Path.Combine(buildPath, "Info.plist");
            PlistDocument plistInfo = new PlistDocument();
            plistInfo.ReadFromFile(plistInfoPath);

            var cfBundleURLTypes = plistInfo.root["CFBundleURLTypes"] != null
                ? plistInfo.root["CFBundleURLTypes"].AsArray()
                : plistInfo.root.CreateArray("CFBundleURLTypes");
            PlistElementDict urlTypeDict = cfBundleURLTypes.AddDict();
            urlTypeDict.SetString("CFBundleTypeRole", "Editor");
            PlistElementArray urlSchemesArray = urlTypeDict.CreateArray("CFBundleURLSchemes");
            urlSchemesArray.AddString("$(PRODUCT_BUNDLE_IDENTIFIER)");

            plistInfo.WriteToFile(plistInfoPath);
        }

        static void AddSwiftPackage(string buildPath)
        {
            string projectPath = PBXProject.GetPBXProjectPath(buildPath);
            PBXProject pbxProject = new PBXProject();
            pbxProject.ReadFromFile(projectPath);

            string mainTarget = pbxProject.GetUnityMainTargetGuid();
            string frameworkTarget = pbxProject.GetUnityFrameworkTargetGuid();

            string packageGuid = pbxProject.AddRemotePackageReferenceAtVersionUpToNextMinor(PackageUrl, PackageVersion);
            pbxProject.AddRemotePackageFrameworkToProject(mainTarget, PackageProduct, packageGuid, false);
            pbxProject.AddRemotePackageFrameworkToProject(frameworkTarget, PackageProduct, packageGuid, false);

            pbxProject.WriteToFile(projectPath);
        }

        static void AddFrameworks(string buildPath, string[] products)
        {
            string projectPath = PBXProject.GetPBXProjectPath(buildPath);
            PBXProject pbxProject = new PBXProject();
            pbxProject.ReadFromFile(projectPath);

            string unityFrameworkTarget = pbxProject.GetUnityFrameworkTargetGuid();
            string mainTarget = pbxProject.GetUnityMainTargetGuid();

            foreach (string product in products)
                AddFramework(pbxProject, unityFrameworkTarget, mainTarget, buildPath, product);

            File.WriteAllText(projectPath, pbxProject.WriteToString());
        }

        static void AddFramework(PBXProject pbxProject, string unityFrameworkTarget, string mainTarget, string buildPath, string product)
        {
            string frameworkSourcePath = FindFramework(product);
            if (frameworkSourcePath == null)
            {
                Debug.LogError($"[Xsolla] iOS: {product}.xcframework not found. The local framework set needs it in a package's " +
                               "Plugins/.../iOS/libs~ folder.");
                return;
            }

            string frameworkName = Path.GetFileName(frameworkSourcePath);
            string frameworksDestinationFolder = Path.Combine(buildPath, "Frameworks");
            Directory.CreateDirectory(frameworksDestinationFolder);

            CopyAndReplaceDirectory(frameworkSourcePath, Path.Combine(frameworksDestinationFolder, frameworkName));

            string fileGuid = pbxProject.AddFile(
                Path.Combine("Frameworks", frameworkName),
                Path.Combine("Frameworks", frameworkName),
                PBXSourceTree.Source
            );

            pbxProject.AddFileToBuild(unityFrameworkTarget, fileGuid);
            pbxProject.AddFileToEmbedFrameworks(mainTarget, fileGuid);
        }

        /// <summary>
        /// The <c>&lt;product&gt;.xcframework</c> in a <c>libs~</c> folder of the project's assets or of an installed
        /// Xsolla package, or null.
        /// </summary>
        static string FindFramework(string product)
        {
            string frameworkName = product + ".xcframework";
            return SearchRoots()
                .Where(Directory.Exists)
                .SelectMany(root => Directory.GetDirectories(root, frameworkName, SearchOption.AllDirectories))
                .FirstOrDefault(path => Path.GetFileName(Path.GetDirectoryName(path)) == "libs~");
        }

        static IEnumerable<string> SearchRoots()
        {
            yield return Application.dataPath;
            foreach (var package in UnityEditor.PackageManager.PackageInfo.GetAllRegisteredPackages())
            {
                if (package.name.StartsWith("com.xsolla."))
                    yield return package.resolvedPath;
            }
        }

        static void CopyAndReplaceDirectory(string srcPath, string dstPath)
        {
            if (Directory.Exists(dstPath))
            {
                Directory.Delete(dstPath, true);
            }
            if (File.Exists(dstPath))
            {
                File.Delete(dstPath);
            }
            Directory.CreateDirectory(dstPath);

            foreach (var file in Directory.GetFiles(srcPath))
            {
                File.Copy(file, Path.Combine(dstPath, Path.GetFileName(file)), true);
            }

            foreach (var dir in Directory.GetDirectories(srcPath))
            {
                CopyAndReplaceDirectory(dir, Path.Combine(dstPath, Path.GetFileName(dir)));
            }
        }
    }
}
#endif
