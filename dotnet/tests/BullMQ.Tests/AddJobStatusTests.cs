using BullMQ;
using Xunit;

namespace BullMQ.Tests;

public class AddJobStatusTests
{
    [Theory]
    [InlineData("added", AddJobStatus.Added)]
    [InlineData("deduplicated", AddJobStatus.Deduplicated)]
    [InlineData("duplicated", AddJobStatus.Duplicated)]
    public void Parse_MapsScriptStatuses(string raw, AddJobStatus expected)
    {
        Assert.Equal(expected, AddJobStatusParser.Parse(raw));
    }

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData("unknown")]
    public void Parse_RejectsUnknownStatuses(string? raw)
    {
        Assert.Throws<BullMQException>(() => AddJobStatusParser.Parse(raw));
    }
}
