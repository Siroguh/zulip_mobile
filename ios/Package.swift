// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "RillCore",
    platforms: [.iOS(.v17), .macOS(.v14)],
    products: [.library(name: "RillCore", targets: ["RillCore"])],
    dependencies: [.package(url: "https://github.com/scinfu/SwiftSoup.git", exact: "2.15.1")],
    targets: [
        .target(name: "RillCore", dependencies: ["SwiftSoup"]),
        .testTarget(name: "RillCoreTests", dependencies: ["RillCore"])
    ]
)
