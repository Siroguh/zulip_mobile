// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "ZurillCore",
    platforms: [.iOS(.v17), .macOS(.v14)],
    products: [.library(name: "ZurillCore", targets: ["ZurillCore"])],
    dependencies: [.package(url: "https://github.com/scinfu/SwiftSoup.git", exact: "2.15.1")],
    targets: [
        .target(name: "ZurillCore", dependencies: ["SwiftSoup"]),
        .testTarget(name: "ZurillCoreTests", dependencies: ["ZurillCore"])
    ]
)
