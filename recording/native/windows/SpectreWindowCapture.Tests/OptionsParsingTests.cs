using Xunit;

namespace SpectreWindowCapture.Tests;

public sealed class OptionsParsingTests
{
    [Fact]
    public void ParseAcceptsWindowRecordingArguments()
    {
        var options =
            Options.Parse([
                "--mode",
                "recording",
                "--source",
                "window",
                "--title",
                "Spectre",
                "--owner-pid",
                "123",
                "--fps",
                "60",
                "--cursor",
                "false",
                "--output",
                "out.mp4",
            ]);

        Assert.Equal(CaptureMode.Recording, options.Mode);
        Assert.Equal(CaptureSource.Window, options.Source);
        Assert.Equal("Spectre", options.Title);
        Assert.Equal(123L, options.OwnerPid);
        Assert.Equal(60, options.Fps);
        Assert.False(options.CaptureCursor);
        Assert.Equal("out.mp4", options.Output);
    }

    [Fact]
    public void ParseAcceptsRegionRecordingArguments()
    {
        var options =
            Options.Parse([
                "--mode",
                "recording",
                "--source",
                "region",
                "--x",
                "10",
                "--y",
                "20",
                "--width",
                "300",
                "--height",
                "200",
                "--output",
                "out.mp4",
            ]);

        Assert.Equal(CaptureSource.Region, options.Source);
        Assert.Equal(new CaptureRect(10, 20, 300, 200), options.Region);
        Assert.Equal(30, options.Fps);
        Assert.True(options.CaptureCursor);
    }

    [Fact]
    public void ParseAcceptsWindowCropFlags()
    {
        var options =
            Options.Parse([
                "--mode",
                "recording",
                "--source",
                "window",
                "--title",
                "Spectre",
                "--owner-pid",
                "99",
                "--crop-x",
                "8",
                "--crop-y",
                "40",
                "--crop-width",
                "640",
                "--crop-height",
                "480",
                "--output",
                "out.mp4",
            ]);

        Assert.Equal(new CaptureRect(8, 40, 640, 480), options.Crop);
        Assert.Null(options.Region);
    }

    [Fact]
    public void ParseRejectsCropOnRegionSource()
    {
        var ex = Assert.Throws<ArgumentException>(() =>
            Options.Parse([
                "--mode",
                "recording",
                "--source",
                "region",
                "--x",
                "0",
                "--y",
                "0",
                "--width",
                "100",
                "--height",
                "100",
                "--crop-x",
                "0",
                "--output",
                "out.mp4",
            ]));
        Assert.Contains("--crop-", ex.Message);
    }

    [Fact]
    public void ParseAcceptsWindowFrameFlagsWithoutTitle()
    {
        var options =
            Options.Parse([
                "--mode",
                "screenshot",
                "--source",
                "window",
                "--owner-pid",
                "99",
                "--frame-x",
                "-1280",
                "--frame-y",
                "40",
                "--frame-width",
                "300",
                "--frame-height",
                "200",
                "--output",
                "out.png",
            ]);

        Assert.Null(options.Title);
        Assert.Equal(new CaptureRect(-1280, 40, 300, 200), options.Frame);
        Assert.Equal(99L, options.OwnerPid);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public void RecordingAcceptsOwnerFrameWithOptionalWindowRelativeCrop(bool cropped)
    {
        List<string> args = [
            "--mode", "recording", "--source", "window", "--owner-pid", "99",
            "--frame-x", "-1280", "--frame-y", "40", "--frame-width", "300", "--frame-height", "200",
            "--output", "out.mp4",
        ];
        if (cropped)
        {
            args.AddRange(["--crop-x", "4", "--crop-y", "6", "--crop-width", "40", "--crop-height", "30"]);
        }
        var options = Options.Parse(args.ToArray());
        Assert.Equal(CaptureMode.Recording, options.Mode);
        Assert.Equal(99L, options.OwnerPid);
        Assert.Null(options.Title);
        Assert.Equal(new CaptureRect(-1280, 40, 300, 200), options.Frame);
        Assert.Equal(cropped ? new CaptureRect(4, 6, 40, 30) : null, options.Crop);
    }

    [Fact]
    public void ParseRejectsFrameTogetherWithTitle()
    {
        var ex = Assert.Throws<ArgumentException>(() =>
            Options.Parse([
                "--mode",
                "screenshot",
                "--source",
                "window",
                "--title",
                "Spectre",
                "--owner-pid",
                "99",
                "--frame-x",
                "0",
                "--frame-y",
                "0",
                "--frame-width",
                "300",
                "--frame-height",
                "200",
                "--output",
                "out.png",
            ]));
        Assert.Contains("mutually exclusive", ex.Message);
    }

    [Fact]
    public void ParseRejectsPartialFrame()
    {
        var ex = Assert.Throws<ArgumentException>(() =>
            Options.Parse([
                "--mode",
                "screenshot",
                "--source",
                "window",
                "--owner-pid",
                "99",
                "--frame-x",
                "0",
                "--frame-y",
                "0",
                "--frame-width",
                "300",
                "--output",
                "out.png",
            ]));
        Assert.Contains("--frame-height is required", ex.Message);
    }

    [Fact]
    public void ParseRejectsWindowSourceWithoutTitleOrFrame()
    {
        var ex = Assert.Throws<ArgumentException>(() =>
            Options.Parse([
                "--mode",
                "screenshot",
                "--source",
                "window",
                "--owner-pid",
                "99",
                "--output",
                "out.png",
            ]));
        Assert.Contains("--title, --window-id or --frame-* is required", ex.Message);
    }

    [Theory]
    [InlineData("4711", 4711L)]
    [InlineData("0x1A2B", 0x1A2BL)]
    [InlineData("-2147481234", -2147481234L)]
    [InlineData("0xFFFFFFFF8000096E", -2147481234L)]
    public void ParseAcceptsWindowIdOnItsOwn(string value, long expected)
    {
        var options = Options.Parse([
            "--mode", "stills", "--source", "window", "--owner-pid", "99", "--window-id", value,
        ]);

        Assert.Equal(expected, options.WindowId);
        Assert.Null(options.Title);
        Assert.Null(options.Frame);
    }

    [Theory]
    [InlineData("non-zero", "--window-id", "0")]
    [InlineData("non-zero", "--window-id", "nope")]
    [InlineData("mutually exclusive", "--window-id", "1", "--title", "Main")]
    [InlineData("mutually exclusive", "--window-id", "1", "--frame-x", "0")]
    public void ParseRejectsInvalidOrCombinedWindowIds(string message, params string[] selector)
    {
        string[] args =
            ["--mode", "screenshot", "--source", "window", "--owner-pid", "99", "--output", "out.png", .. selector];
        var ex = Assert.Throws<ArgumentException>(() => Options.Parse(args));
        Assert.Contains(message, ex.Message);
    }

    [Fact]
    public void ParseRejectsWindowIdOnRegionSource()
    {
        var ex = Assert.Throws<ArgumentException>(() =>
            Options.Parse([
                "--mode", "recording", "--source", "region", "--x", "0", "--y", "0",
                "--width", "100", "--height", "100", "--window-id", "1", "--output", "out.mp4",
            ]));
        Assert.Contains("--window-id is only valid", ex.Message);
    }

    [Fact]
    public void ParseRejectsFrameOnRegionSource()
    {
        var ex = Assert.Throws<ArgumentException>(() =>
            Options.Parse([
                "--mode",
                "recording",
                "--source",
                "region",
                "--x",
                "0",
                "--y",
                "0",
                "--width",
                "100",
                "--height",
                "100",
                "--frame-x",
                "0",
                "--output",
                "out.mp4",
            ]));
        Assert.Contains("--frame-", ex.Message);
    }

    public static IEnumerable<object[]> InvalidArgumentCases()
    {
        yield return new object[] { "--output is required", Array.Empty<string>() };
        yield return new object[] { "Unknown argument", new[] { "--unknown", "value" } };
        yield return
            new object[] { "--cursor must be true or false", new[] { "--cursor", "1", "--output", "out.mp4" } };
        yield return new object[]
        {
            "--width is required",
            new[]
            {
                "--mode", "recording", "--source", "region", "--x", "0", "--y", "0", "--height", "100",
                "--output", "out.mp4",
            },
        };
    }

    [Theory]
    [MemberData(nameof(InvalidArgumentCases))]
    public void ParseRejectsInvalidArguments(string messageFragment, string[] args)
    {
        var ex = Assert.Throws<ArgumentException>(() => Options.Parse(args));

        Assert.Contains(messageFragment, ex.Message);
    }

    [Fact]
    public void NormalizeDropsLeakedProgramPathAndParsesRegionSmokeArgv()
    {
        var normalized =
            Options.NormalizeIncomingArgs([
                @"C:\Users\Mattone User\AppData\Local\spectre\helpers\spectre-window-capture.exe",
                "--mode",
                "recording",
                "--source",
                "region",
                "--x",
                "160",
                "--y",
                "160",
                "--width",
                "360",
                "--height",
                "180",
                "--fps",
                "30",
                "--cursor",
                "true",
                "--output",
                @"C:\Users\Mattone User\AppData\Local\Temp\spectre-wgc-region-smoke.mp4",
            ]);

        var options = Options.Parse(normalized);

        Assert.Equal(CaptureSource.Region, options.Source);
        Assert.Equal(CaptureMode.Recording, options.Mode);
        Assert.Equal(new CaptureRect(160, 160, 360, 180), options.Region);
        Assert.Equal(30, options.Fps);
        Assert.True(options.CaptureCursor);
    }

    [Fact]
    public void NormalizeReadsArgsFileOfOneTokenPerLine()
    {
        var path = Path.GetTempFileName();
        try
        {
            File.WriteAllLines(
                path,
                [
                    "--mode",
                    "recording",
                    "--source",
                    "region",
                    "--x",
                    "160",
                    "--y",
                    "160",
                    "--width",
                    "360",
                    "--height",
                    "180",
                    "--fps",
                    "30",
                    "--cursor",
                    "true",
                    "--output",
                    "out.mp4",
                    "",
                ]);

            var options = Options.Parse(Options.NormalizeIncomingArgs(["@" + path]));

            Assert.Equal(CaptureSource.Region, options.Source);
            Assert.Equal(new CaptureRect(160, 160, 360, 180), options.Region);
            Assert.Equal("out.mp4", options.Output);
        }
        finally
        {
            File.Delete(path);
        }
    }

    [Fact]
    public void NormalizeRejectsMissingArgsFile()
    {
        var missing = Path.Combine(Path.GetTempPath(), "spectre-wgc-missing-args.txt");
        File.Delete(missing);

        var ex = Assert.Throws<ArgumentException>(() => Options.NormalizeIncomingArgs(["@" + missing]));

        Assert.Contains(missing, ex.Message);
    }
}
