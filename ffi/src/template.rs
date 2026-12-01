//! a template laid out for a page, the tablet's papers in rmapi's versions, and the template
//! a page names

use std::sync::Arc;

use rmapi::ItemId;
use rmapi::files::template::{LayoutError, PageSize, PageTemplate, Paper};

use crate::error::family;
use crate::files::FfiTemplate;
use crate::views::TemplateMarks;

/// one of the tablet's papers, which rmapi has its own version of
///
/// The `Landscape` ones, named `LS ` then the paper, are the tablet's papers for a landscape
/// notebook's pages.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiPaper {
    /// nothing drawn
    Blank,
    /// an isometric grid: lines at 30 degrees each way, and upright through their crossings
    Isometric,
    /// music staves of five lines, 107 pixels high
    Notes,
    /// two-point perspective: lines from a vanishing point at each side, over level rules
    Perspective1,
    /// one-point perspective: rectangles nested toward the middle, and lines out from it
    Perspective2,
    /// eight framed bass tab staves of four lines
    BassTab,
    /// calligraphy guides: bands of rules 48 pixels apart, all but one dashed, crossed by
    /// slanted lines
    CalligraphyLarge,
    /// calligraphy guides: bands of rules 40.2 pixels apart, all but one dashed, crossed by
    /// slanted lines
    CalligraphyMedium,
    /// a box at the start of each rule, under a heading marked Deadline
    Checklist,
    /// Cornell notes: rules 76.4 pixels apart beside a cue column, over a space for a summary
    Cornell,
    /// a day planner: a Day heading, a date, and rules 116.5 pixels apart beside a time column
    Day,
    /// small square dots 78 pixels apart
    DotsLarge,
    /// small square dots 42.5 pixels apart
    DotsSmall,
    /// small square dots 42.5 pixels apart on the lower half of the page
    DotsSmallBottom,
    /// small square dots 42.5 pixels apart on the upper half of the page
    DotsSmallTop,
    /// storyboard frames two across, each over five rules
    FourStoryboards,
    /// squares of 78.3 pixels on the lower half of the page
    GridBottom,
    /// squares of 104 pixels
    GridLarge,
    /// squares of 104 pixels, right of a blank margin
    GridMarginLarge,
    /// squares of 78.3 pixels, right of a blank margin
    GridMarginMedium,
    /// squares of 78.3 pixels
    GridMedium,
    /// squares of 52 pixels
    GridSmall,
    /// squares of 78.3 pixels on the upper half of the page
    GridTop,
    /// guitar chord boxes, four across
    GuitarChords,
    /// six framed guitar tab staves of six lines
    GuitarTab,
    /// hexagons with sides of 64.8 pixels
    HexagonLarge,
    /// hexagons with sides of 50.6 pixels
    HexagonMedium,
    /// hexagons with sides of 25.3 pixels
    HexagonSmall,
    /// rules 78.7 pixels apart on the lower half of the page
    LinedBottom,
    /// a rule for a heading, then rules 78.7 pixels apart
    LinedHeading,
    /// rules 78.7 pixels apart on the upper half of the page
    LinedTop,
    /// rules 97 pixels apart, with a space above
    LinesLarge,
    /// rules 78.7 pixels apart, with a space above
    LinesMedium,
    /// rules 52 pixels apart
    LinesSmall,
    /// rules 97 pixels apart, with a margin line
    MarginLarge,
    /// rules 78.7 pixels apart, with a margin line
    MarginMedium,
    /// rules 52 pixels apart, with a margin line
    MarginSmall,
    /// large storyboard frames one across, each over six rules
    OneStoryboard,
    /// four piano grand staves, two staves of five lines joined by a brace
    PianoSheetLarge,
    /// five piano grand staves, two staves of five lines joined by a brace
    PianoSheetMedium,
    /// six piano grand staves, two staves of five lines joined by a brace
    PianoSheetSmall,
    /// storyboard frames one across, each over five rules
    TwoStoryboards,
    /// US college ruled: rules 62 pixels apart, with a double margin line
    UsCollege,
    /// US legal ruled: rules 56.5 pixels apart, with a double margin line
    UsLegal,
    /// a week planner: a column for each day, Monday to Sunday, under a Week heading
    Week,
    /// a week planner: a box per day, Monday to Thursday two to a row, then Friday to Sunday
    Week2,
    /// a week planner: a column for each day, Sunday to Saturday, under a Week heading
    WeekUs,
    /// calligraphy guides: bands of rules 48 pixels apart, all but one dashed, crossed by slanted
    /// lines
    LandscapeCalligraphyLarge,
    /// calligraphy guides: bands of rules 40.6 pixels apart, all but one dashed, crossed by slanted
    /// lines
    LandscapeCalligraphyMedium,
    /// a box at the start of each rule, under a heading marked Deadline
    LandscapeChecklist,
    /// a box at the start of each rule, in two columns, under a heading marked Deadline
    LandscapeChecklistDouble,
    /// a day planner: a Day heading, a date, and rules 116.5 pixels apart beside a time column
    LandscapeDayPlanner,
    /// small square dots 42.5 pixels apart on the lower half of the page
    LandscapeDotsBottom,
    /// small square dots 42.5 pixels apart on the upper half of the page
    LandscapeDotsTop,
    /// storyboard frames two across, each over three rules
    LandscapeFourStoryboards,
    /// squares of 78.3 pixels on the lower half of the page
    LandscapeGridBottom,
    /// squares of 104 pixels, right of a blank margin
    LandscapeGridMarginLarge,
    /// squares of 78.3 pixels, right of a blank margin
    LandscapeGridMarginMedium,
    /// squares of 78.3 pixels on the upper half of the page
    LandscapeGridTop,
    /// rules 78.7 pixels apart on the lower half of the page
    LandscapeLinesBottom,
    /// rules 78.7 pixels apart, with a space above
    LandscapeLinesMedium,
    /// rules 52 pixels apart
    LandscapeLinesSmall,
    /// rules 78.7 pixels apart on the upper half of the page
    LandscapeLinesTop,
    /// rules 78.7 pixels apart, with a margin line
    LandscapeMarginMedium,
    /// rules 52 pixels apart, with a margin line
    LandscapeMarginSmall,
    /// a wide storyboard frame over rules
    LandscapeOneStoryboard,
    /// a tall storyboard frame beside rules
    LandscapeOneStoryboard2,
    /// three piano grand staves, two staves of five lines 27 pixels apart joined by a brace
    LandscapePianoSheetLarge,
    /// three piano grand staves, two staves of five lines 22 pixels apart joined by a brace
    LandscapePianoSheetMedium,
    /// four piano grand staves, two staves of five lines 18 pixels apart joined by a brace
    LandscapePianoSheetSmall,
    /// storyboard frames two across, each over eight rules
    LandscapeTwoStoryboards,
    /// a week planner: a column for each day, Monday to Sunday, under a Week heading
    LandscapeWeek,
    /// a week planner: a column for each day, Sunday to Saturday, under a Week heading
    LandscapeWeekUs,
}

impl From<FfiPaper> for Paper {
    fn from(paper: FfiPaper) -> Self {
        match paper {
            FfiPaper::Blank => Self::Blank,
            FfiPaper::Isometric => Self::Isometric,
            FfiPaper::Notes => Self::Notes,
            FfiPaper::Perspective1 => Self::Perspective1,
            FfiPaper::Perspective2 => Self::Perspective2,
            FfiPaper::BassTab => Self::BassTab,
            FfiPaper::CalligraphyLarge => Self::CalligraphyLarge,
            FfiPaper::CalligraphyMedium => Self::CalligraphyMedium,
            FfiPaper::Checklist => Self::Checklist,
            FfiPaper::Cornell => Self::Cornell,
            FfiPaper::Day => Self::Day,
            FfiPaper::DotsLarge => Self::DotsLarge,
            FfiPaper::DotsSmall => Self::DotsSmall,
            FfiPaper::DotsSmallBottom => Self::DotsSmallBottom,
            FfiPaper::DotsSmallTop => Self::DotsSmallTop,
            FfiPaper::FourStoryboards => Self::FourStoryboards,
            FfiPaper::GridBottom => Self::GridBottom,
            FfiPaper::GridLarge => Self::GridLarge,
            FfiPaper::GridMarginLarge => Self::GridMarginLarge,
            FfiPaper::GridMarginMedium => Self::GridMarginMedium,
            FfiPaper::GridMedium => Self::GridMedium,
            FfiPaper::GridSmall => Self::GridSmall,
            FfiPaper::GridTop => Self::GridTop,
            FfiPaper::GuitarChords => Self::GuitarChords,
            FfiPaper::GuitarTab => Self::GuitarTab,
            FfiPaper::HexagonLarge => Self::HexagonLarge,
            FfiPaper::HexagonMedium => Self::HexagonMedium,
            FfiPaper::HexagonSmall => Self::HexagonSmall,
            FfiPaper::LinedBottom => Self::LinedBottom,
            FfiPaper::LinedHeading => Self::LinedHeading,
            FfiPaper::LinedTop => Self::LinedTop,
            FfiPaper::LinesLarge => Self::LinesLarge,
            FfiPaper::LinesMedium => Self::LinesMedium,
            FfiPaper::LinesSmall => Self::LinesSmall,
            FfiPaper::MarginLarge => Self::MarginLarge,
            FfiPaper::MarginMedium => Self::MarginMedium,
            FfiPaper::MarginSmall => Self::MarginSmall,
            FfiPaper::OneStoryboard => Self::OneStoryboard,
            FfiPaper::PianoSheetLarge => Self::PianoSheetLarge,
            FfiPaper::PianoSheetMedium => Self::PianoSheetMedium,
            FfiPaper::PianoSheetSmall => Self::PianoSheetSmall,
            FfiPaper::TwoStoryboards => Self::TwoStoryboards,
            FfiPaper::UsCollege => Self::UsCollege,
            FfiPaper::UsLegal => Self::UsLegal,
            FfiPaper::Week => Self::Week,
            FfiPaper::Week2 => Self::Week2,
            FfiPaper::WeekUs => Self::WeekUs,
            FfiPaper::LandscapeCalligraphyLarge => Self::LandscapeCalligraphyLarge,
            FfiPaper::LandscapeCalligraphyMedium => Self::LandscapeCalligraphyMedium,
            FfiPaper::LandscapeChecklist => Self::LandscapeChecklist,
            FfiPaper::LandscapeChecklistDouble => Self::LandscapeChecklistDouble,
            FfiPaper::LandscapeDayPlanner => Self::LandscapeDayPlanner,
            FfiPaper::LandscapeDotsBottom => Self::LandscapeDotsBottom,
            FfiPaper::LandscapeDotsTop => Self::LandscapeDotsTop,
            FfiPaper::LandscapeFourStoryboards => Self::LandscapeFourStoryboards,
            FfiPaper::LandscapeGridBottom => Self::LandscapeGridBottom,
            FfiPaper::LandscapeGridMarginLarge => Self::LandscapeGridMarginLarge,
            FfiPaper::LandscapeGridMarginMedium => Self::LandscapeGridMarginMedium,
            FfiPaper::LandscapeGridTop => Self::LandscapeGridTop,
            FfiPaper::LandscapeLinesBottom => Self::LandscapeLinesBottom,
            FfiPaper::LandscapeLinesMedium => Self::LandscapeLinesMedium,
            FfiPaper::LandscapeLinesSmall => Self::LandscapeLinesSmall,
            FfiPaper::LandscapeLinesTop => Self::LandscapeLinesTop,
            FfiPaper::LandscapeMarginMedium => Self::LandscapeMarginMedium,
            FfiPaper::LandscapeMarginSmall => Self::LandscapeMarginSmall,
            FfiPaper::LandscapeOneStoryboard => Self::LandscapeOneStoryboard,
            FfiPaper::LandscapeOneStoryboard2 => Self::LandscapeOneStoryboard2,
            FfiPaper::LandscapePianoSheetLarge => Self::LandscapePianoSheetLarge,
            FfiPaper::LandscapePianoSheetMedium => Self::LandscapePianoSheetMedium,
            FfiPaper::LandscapePianoSheetSmall => Self::LandscapePianoSheetSmall,
            FfiPaper::LandscapeTwoStoryboards => Self::LandscapeTwoStoryboards,
            FfiPaper::LandscapeWeek => Self::LandscapeWeek,
            FfiPaper::LandscapeWeekUs => Self::LandscapeWeekUs,
        }
    }
}

impl From<Paper> for FfiPaper {
    fn from(paper: Paper) -> Self {
        match paper {
            Paper::Isometric => Self::Isometric,
            Paper::Notes => Self::Notes,
            Paper::Perspective1 => Self::Perspective1,
            Paper::Perspective2 => Self::Perspective2,
            Paper::BassTab => Self::BassTab,
            Paper::CalligraphyLarge => Self::CalligraphyLarge,
            Paper::CalligraphyMedium => Self::CalligraphyMedium,
            Paper::Checklist => Self::Checklist,
            Paper::Cornell => Self::Cornell,
            Paper::Day => Self::Day,
            Paper::DotsLarge => Self::DotsLarge,
            Paper::DotsSmall => Self::DotsSmall,
            Paper::DotsSmallBottom => Self::DotsSmallBottom,
            Paper::DotsSmallTop => Self::DotsSmallTop,
            Paper::FourStoryboards => Self::FourStoryboards,
            Paper::GridBottom => Self::GridBottom,
            Paper::GridLarge => Self::GridLarge,
            Paper::GridMarginLarge => Self::GridMarginLarge,
            Paper::GridMarginMedium => Self::GridMarginMedium,
            Paper::GridMedium => Self::GridMedium,
            Paper::GridSmall => Self::GridSmall,
            Paper::GridTop => Self::GridTop,
            Paper::GuitarChords => Self::GuitarChords,
            Paper::GuitarTab => Self::GuitarTab,
            Paper::HexagonLarge => Self::HexagonLarge,
            Paper::HexagonMedium => Self::HexagonMedium,
            Paper::HexagonSmall => Self::HexagonSmall,
            Paper::LinedBottom => Self::LinedBottom,
            Paper::LinedHeading => Self::LinedHeading,
            Paper::LinedTop => Self::LinedTop,
            Paper::LinesLarge => Self::LinesLarge,
            Paper::LinesMedium => Self::LinesMedium,
            Paper::LinesSmall => Self::LinesSmall,
            Paper::MarginLarge => Self::MarginLarge,
            Paper::MarginMedium => Self::MarginMedium,
            Paper::MarginSmall => Self::MarginSmall,
            Paper::OneStoryboard => Self::OneStoryboard,
            Paper::PianoSheetLarge => Self::PianoSheetLarge,
            Paper::PianoSheetMedium => Self::PianoSheetMedium,
            Paper::PianoSheetSmall => Self::PianoSheetSmall,
            Paper::TwoStoryboards => Self::TwoStoryboards,
            Paper::UsCollege => Self::UsCollege,
            Paper::UsLegal => Self::UsLegal,
            Paper::Week => Self::Week,
            Paper::Week2 => Self::Week2,
            Paper::WeekUs => Self::WeekUs,
            Paper::LandscapeCalligraphyLarge => Self::LandscapeCalligraphyLarge,
            Paper::LandscapeCalligraphyMedium => Self::LandscapeCalligraphyMedium,
            Paper::LandscapeChecklist => Self::LandscapeChecklist,
            Paper::LandscapeChecklistDouble => Self::LandscapeChecklistDouble,
            Paper::LandscapeDayPlanner => Self::LandscapeDayPlanner,
            Paper::LandscapeDotsBottom => Self::LandscapeDotsBottom,
            Paper::LandscapeDotsTop => Self::LandscapeDotsTop,
            Paper::LandscapeFourStoryboards => Self::LandscapeFourStoryboards,
            Paper::LandscapeGridBottom => Self::LandscapeGridBottom,
            Paper::LandscapeGridMarginLarge => Self::LandscapeGridMarginLarge,
            Paper::LandscapeGridMarginMedium => Self::LandscapeGridMarginMedium,
            Paper::LandscapeGridTop => Self::LandscapeGridTop,
            Paper::LandscapeLinesBottom => Self::LandscapeLinesBottom,
            Paper::LandscapeLinesMedium => Self::LandscapeLinesMedium,
            Paper::LandscapeLinesSmall => Self::LandscapeLinesSmall,
            Paper::LandscapeLinesTop => Self::LandscapeLinesTop,
            Paper::LandscapeMarginMedium => Self::LandscapeMarginMedium,
            Paper::LandscapeMarginSmall => Self::LandscapeMarginSmall,
            Paper::LandscapeOneStoryboard => Self::LandscapeOneStoryboard,
            Paper::LandscapeOneStoryboard2 => Self::LandscapeOneStoryboard2,
            Paper::LandscapePianoSheetLarge => Self::LandscapePianoSheetLarge,
            Paper::LandscapePianoSheetMedium => Self::LandscapePianoSheetMedium,
            Paper::LandscapePianoSheetSmall => Self::LandscapePianoSheetSmall,
            Paper::LandscapeTwoStoryboards => Self::LandscapeTwoStoryboards,
            Paper::LandscapeWeek => Self::LandscapeWeek,
            Paper::LandscapeWeekUs => Self::LandscapeWeekUs,
            _ => Self::Blank,
        }
    }
}

/// the template a page names in its `.content`
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiPageTemplate {
    /// one of the tablet's own papers
    BuiltIn {
        /// the paper
        paper: FfiPaper,
    },
    /// a template item of the account
    Account {
        /// the template item
        id: ItemId,
        /// whether the page names it with `:l` rather than `:p`
        landscape: bool,
    },
    /// a template the tablet holds that rmapi has no version of
    OnTablet {
        /// the name the page gives it by
        name: String,
    },
}

family! {
    /// why a template could not be laid out
    FfiLayoutError {
        /// a size no page could have
        PageSize {},
        /// an expression names something nothing defines
        Undefined {},
        /// a value is not as the format writes it
        Malformed {},
        /// it draws more than a page could show
        TooLarge {},
    }
}

impl From<LayoutError> for FfiLayoutError {
    fn from(error: LayoutError) -> Self {
        let description = error.to_string();
        match error {
            LayoutError::Undefined => Self::Undefined { description },
            LayoutError::Malformed => Self::Malformed { description },
            _ => Self::TooLarge { description },
        }
    }
}

/// the template a page's `template` names, or none for an empty name or a `:p` or `:l` name whose
/// id does not read
#[uniffi::export]
#[must_use]
pub fn page_template(name: String) -> Option<FfiPageTemplate> {
    page_template_of(PageTemplate::parse(&name)?)
}

/// `template` as the host reads it, or `None` for a kind a newer core added
pub(crate) fn page_template_of(template: PageTemplate) -> Option<FfiPageTemplate> {
    match template {
        PageTemplate::BuiltIn(paper) => Some(FfiPageTemplate::BuiltIn {
            paper: paper.into(),
        }),
        PageTemplate::Account { id, landscape } => Some(FfiPageTemplate::Account { id, landscape }),
        PageTemplate::OnTablet { name } => Some(FfiPageTemplate::OnTablet { name }),
        _ => None,
    }
}

impl From<FfiPageTemplate> for PageTemplate {
    fn from(template: FfiPageTemplate) -> Self {
        match template {
            FfiPageTemplate::BuiltIn { paper } => Self::BuiltIn(paper.into()),
            FfiPageTemplate::Account { id, landscape } => Self::Account { id, landscape },
            FfiPageTemplate::OnTablet { name } => Self::OnTablet { name },
        }
    }
}

/// the name a page gives the tablet's paper `paper` by, as the tablet writes it
#[uniffi::export]
#[must_use]
pub fn built_in_page_name(paper: FfiPaper) -> String {
    Paper::from(paper).page_name().to_owned()
}

#[uniffi::export]
impl FfiTemplate {
    /// rmapi's version of the tablet's paper `paper`
    #[uniffi::constructor]
    #[must_use]
    pub fn built_in(paper: FfiPaper) -> Arc<Self> {
        Self::wrap(Paper::from(paper).template())
    }

    /// what it draws on a screen `width` by `height` pixels, on a page `page_height` tall, as a
    /// template buffer
    ///
    /// # Errors
    /// An `FfiLayoutError` if `PageSize` refuses the size or it cannot be worked out.
    pub fn layout(
        &self,
        width: f32,
        height: f32,
        page_height: f32,
    ) -> Result<TemplateMarks, FfiLayoutError> {
        let size = PageSize::new(width, height)
            .and_then(|size| size.scrolled(page_height))
            .map_err(|error| FfiLayoutError::PageSize {
                description: error.to_string(),
            })?;
        let drawing = self.lock().layout(size)?;
        Ok(TemplateMarks(rmapi::views::template::encode(&drawing)))
    }
}
