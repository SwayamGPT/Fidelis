using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;

namespace Fidelis.WinUI.Pages;

/// <summary>A page not moved to WinUI yet (step 3 of the move): it says so instead of showing a broken page.</summary>
public sealed partial class PlaceholderPage : Page
{
    public PlaceholderPage() { InitializeComponent(); }
    protected override void OnNavigatedTo(NavigationEventArgs e) => Heading.Text = e.Parameter as string ?? "";
}
