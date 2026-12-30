pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "booking.hotels"
include("booking-hotels-service")
include("config-server")
include("eureka-server")
include("gateway-server")
include("user-service")
include("statistic-service")
include("payment-service")
include("common-observability")