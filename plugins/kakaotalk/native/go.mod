module github.com/frrad/mooo/nexusmobile

go 1.27.4

require (
	github.com/frrad/mooo v0.0.0-20261129005116-5e59f275c86e
	github.com/skip2/go-qrcode v0.0.0-20200617195104-da1b6568686e
)

require (
	go.mongodb.org/mongo-driver/v2 v2.10.1 // indirect
	golang.org/x/mobile v0.0.0-20261011034528-197770444867 // indirect
	golang.org/x/mod v0.42.0 // indirect
	golang.org/x/sync v0.25.0 // indirect
	golang.org/x/text v0.44.0 // indirect
	golang.org/x/tools v0.52.0 // indirect
)

tool (
	golang.org/x/mobile/cmd/gobind
	golang.org/x/mobile/cmd/gomobile
)
