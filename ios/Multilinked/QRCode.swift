import SwiftUI
import UIKit
import AVFoundation
import CoreImage.CIFilterBuiltins

/// QR linking screens: show my code, or scan the other phone's code. Works offline.

struct MyCodeSheet: View {
    @EnvironmentObject var mesh: Mesh
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(spacing: 10) {
            Text(mesh.shownName).font(.system(size: 18, weight: .bold)).foregroundColor(Theme.text)
            Text("Scan this with the other phone").font(.system(size: 13)).foregroundColor(Theme.muted)
            if let image = qrImage(mesh.myCode) {
                Image(uiImage: image)
                    .interpolation(.none)
                    .resizable()
                    .frame(width: 240, height: 240)
                    .accessibilityLabel("QR code for linking to this phone")
            }
            Button("Close") { dismiss() }.padding(.top, 8)
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color.white.ignoresSafeArea())           // QR codes need a light background
    }

    private func qrImage(_ text: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        guard let out = filter.outputImage?.transformed(by: CGAffineTransform(scaleX: 10, y: 10)),
              let cg = CIContext().createCGImage(out, from: out.extent) else { return nil }
        return UIImage(cgImage: cg)
    }
}

struct ScannerSheet: View {
    let onCode: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var allowed: Bool?

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if allowed == true { CameraScanner(onCode: onCode).ignoresSafeArea() }
            VStack {
                Spacer()
                Text(allowed == false ? "Allow the camera in Settings > Multilinked to scan codes."
                                      : "Point at the code on the other phone")
                    .font(.system(size: 14)).foregroundColor(.white).multilineTextAlignment(.center)
                Button("Cancel") { dismiss() }.foregroundColor(.white).padding(.top, 12)
            }
            .padding(24)
        }
        .onAppear {
            AVCaptureDevice.requestAccess(for: .video) { ok in DispatchQueue.main.async { allowed = ok } }
        }
    }
}

private struct CameraScanner: UIViewControllerRepresentable {
    let onCode: (String) -> Void
    func makeUIViewController(context: Context) -> ScannerController {
        let c = ScannerController()
        c.onCode = onCode
        return c
    }
    func updateUIViewController(_ uiViewController: ScannerController, context: Context) {}
}

final class ScannerController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onCode: ((String) -> Void)?
    private let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "qr.camera")     // starting the camera blocks, keep it off the main thread
    private var preview: AVCaptureVideoPreviewLayer?
    private var done = false

    override func viewDidLoad() {
        super.viewDidLoad()
        guard let camera = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: camera),
              session.canAddInput(input) else { return }
        session.addInput(input)
        let output = AVCaptureMetadataOutput()
        guard session.canAddOutput(output) else { return }
        session.addOutput(output)
        output.setMetadataObjectsDelegate(self, queue: .main)
        output.metadataObjectTypes = [.qr]
        let layer = AVCaptureVideoPreviewLayer(session: session)
        layer.videoGravity = .resizeAspectFill
        view.layer.addSublayer(layer)
        preview = layer
        queue.async { [session] in session.startRunning() }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        preview?.frame = view.bounds
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        queue.async { [session] in session.stopRunning() }
    }

    func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject],
                        from connection: AVCaptureConnection) {
        guard !done, let code = (objects.first as? AVMetadataMachineReadableCodeObject)?.stringValue else { return }
        done = true
        onCode?(code)
    }
}
